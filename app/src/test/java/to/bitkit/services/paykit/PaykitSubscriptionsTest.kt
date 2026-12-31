package to.bitkit.services.paykit

import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.synonym.paykit.BillingPeriod
import com.synonym.paykit.PeriodView
import com.synonym.paykit.Recurrence
import com.synonym.paykit.RecurrenceUnit
import com.synonym.paykit.RecurringRequest
import com.synonym.paykit.RecurringRequestStatus
import com.synonym.paykit.RequestDestination
import com.synonym.paykit.RequestId
import com.synonym.paykit.StoppedBy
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
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.mockito.stubbing.Answer
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitSubscriptionsTest {
    companion object {
        /** The JVM class holding Paykit's top-level functions, which Kotlin cannot name. */
        private const val PAYKIT_FUNCTIONS_CLASS = "com.synonym.paykit.PaykitKt"
        private const val DAY = 86_400_000uL
        private const val START = 864_000_000uL
        private val UNANSWERED = setOf(RecurringRequestStatus.OPEN, RecurringRequestStatus.REJECTED)
    }

    private val recurrence =
        Recurrence(every = 1uL, unit = RecurrenceUnit.DAY, anchor = START, startsAt = START, endsAt = null)

    private fun day(index: ULong) = BillingPeriod(START + index * DAY, START + (index + 1uL) * DAY)

    @Test
    fun `the next period is the first one after now that isn't paid`() = withDays {
        val now = (START + DAY + DAY / 2uL).toLong()

        assertEquals(day(0uL), PaykitBillingPeriods.upcoming(recurrence, emptyList(), 0L).first())
        assertEquals(day(2uL), PaykitBillingPeriods.upcoming(recurrence, emptyList(), now).first())
        assertEquals(day(4uL), PaykitBillingPeriods.upcoming(recurrence, listOf(day(2uL), day(3uL)), now).first())
    }

    @Test
    fun `recurrence returns consecutive upcoming periods`() = withDays {
        val now = (START + DAY / 2uL).toLong()

        val periods = PaykitBillingPeriods.upcoming(recurrence, emptyList(), now).take(3).toList()

        assertEquals(listOf(day(1uL), day(2uL), day(3uL)), periods)
    }

    @Test
    fun `a period that doesn't move forward ends the search`() = withDays(stuckAt = day(2uL)) {
        val now = (START + DAY + DAY / 2uL).toLong()

        assertTrue(PaykitBillingPeriods.upcoming(recurrence, listOf(day(2uL)), now).none())
        assertEquals(listOf(day(1uL), day(2uL)), PaykitBillingPeriods.through(recurrence, now, Long.MAX_VALUE))
    }

    @Test
    fun `a running subscription is reminded at each of its next unpaid periods`() = withDays {
        val paid = listOf(day(0uL), day(2uL))
        val running = incoming(RecurringRequestStatus.SUBSCRIBED, paid = paid, nowMs = START.toLong())
        val open = incoming(RecurringRequestStatus.OPEN, paid = emptyList(), nowMs = START.toLong())

        val reminders = PaykitSubscriptionReminders.reminders(listOf(running, open), START.toLong())

        assertEquals(PaykitSubscriptionReminders.MAX_REMINDERS, reminders.size)
        val expected = listOf(1uL, 3uL, 4uL).map { day(it).startsAt.toLong() }
        assertEquals(expected, reminders.take(3).map { it.atMs })
    }

    @Test
    fun `the nearest periods of all subscriptions share the reminders`() = withDays {
        val first = incoming(RecurringRequestStatus.SUBSCRIBED, emptyList(), START.toLong())
        val second = first.copy(id = RequestId(ByteArray(32) { 1 }, ByteArray(32) { 3 }))

        val reminders = PaykitSubscriptionReminders.reminders(listOf(first, second), START.toLong())

        assertEquals(PaykitSubscriptionReminders.MAX_REMINDERS, reminders.map { it.name }.toSet().size)
        assertEquals(day(16uL).startsAt.toLong(), reminders.last().atMs)
    }

    @Test
    fun `a recurring request is payable for its current unpaid period`() = withDays {
        val now = (START + DAY / 2uL).toLong()

        val open = incoming(RecurringRequestStatus.OPEN, paid = emptyList(), nowMs = now)
        val paid = incoming(RecurringRequestStatus.SUBSCRIBED, paid = listOf(day(0uL)), nowMs = now)

        assertEquals(PaykitIncomingRequest.Status.PAYABLE, open.status)
        assertEquals(day(0uL), open.period)
        assertEquals(false, open.isSubscribed)
        assertEquals(PaykitIncomingRequest.Status.PAID, paid.status)
        assertNull(paid.period)
    }

    @Test
    fun `each period missed since the subscription was accepted is due, oldest first`() = withDays {
        val now = (START + 3uL * DAY + DAY / 2uL).toLong()

        val running = incoming(RecurringRequestStatus.SUBSCRIBED, listOf(day(0uL), day(2uL)), now, acceptedAtMs = 0L)
        val payments = running.duePayments()

        assertEquals(PaykitIncomingRequest.Status.PAYABLE, running.status)
        assertNull(running.period)
        assertEquals(listOf(day(1uL), day(3uL)), payments.map { it.period })
        assertTrue(payments.all { it.isPayable && it.isSubscribed })
        assertEquals(3, (payments.map { it.key } + running.key).toSet().size)
    }

    @Test
    fun `no period that ended before the subscription was accepted is due`() = withDays {
        val acceptedAt = (START + 2uL * DAY + DAY / 2uL).toLong()
        val now = (START + 3uL * DAY + DAY / 2uL).toLong()

        val running = incoming(RecurringRequestStatus.SUBSCRIBED, emptyList(), now, acceptedAtMs = acceptedAt)

        assertEquals(listOf(day(2uL), day(3uL)), running.duePeriods)
    }

    @Test
    fun `a period an attempt may have paid stays pending while the others can be paid`() = withDays {
        val now = (START + DAY + DAY / 2uL).toLong()

        val one = incoming(
            RecurringRequestStatus.SUBSCRIBED,
            emptyList(),
            now,
            acceptedAtMs = 0L,
            attempted = setOf(day(0uL)),
        )
        val all = incoming(
            RecurringRequestStatus.SUBSCRIBED,
            emptyList(),
            now,
            acceptedAtMs = 0L,
            attempted = setOf(day(0uL), day(1uL)),
        )

        assertEquals(PaykitIncomingRequest.Status.PAYABLE, one.status)
        assertEquals(
            listOf(PaykitIncomingRequest.Status.BEING_PAID, PaykitIncomingRequest.Status.PAYABLE),
            one.duePayments().map { it.status },
        )
        assertEquals(PaykitIncomingRequest.Status.BEING_PAID, all.status)
        assertFalse(all.duePayments().any { it.isPayable })
        assertTrue(all.isRunning)
    }

    @Test
    fun `a period that may already be paid needs a check, and one this wallet is paying is pending`() = withDays {
        val now = (START + 2uL * DAY + DAY / 2uL).toLong()

        val payments = incoming(
            RecurringRequestStatus.SUBSCRIBED,
            emptyList(),
            now,
            acceptedAtMs = 0L,
            // Paykit doesn't know yet that this one is being paid.
            attempted = setOf(day(2uL)),
            mayBePaid = listOf(day(0uL)),
            beingPaid = listOf(day(1uL)),
        ).duePayments()

        assertEquals(
            listOf(
                PaykitIncomingRequest.Status.MAY_BE_PAID,
                PaykitIncomingRequest.Status.BEING_PAID,
                PaykitIncomingRequest.Status.BEING_PAID,
            ),
            payments.map { it.status },
        )
        assertFalse(payments.any { it.isPayable || it.isOver })
        assertEquals(
            listOf(null, null, PaykitIncomingRequest.Status.PAYABLE),
            payments.map { it.statusBeforePayment },
            "only the last is open again if its payment is never made",
        )
    }

    @Test
    fun `a period being paid isn't open again once its subscription was canceled`() = withDays {
        val payment = incoming(
            RecurringRequestStatus.CANCELLED,
            listOf(day(0uL)),
            (START + DAY + DAY / 2uL).toLong(),
            acceptedAtMs = 0L,
            attempted = setOf(day(1uL)),
        ).duePayments().single()

        assertEquals(PaykitIncomingRequest.Status.BEING_PAID, payment.status)
        assertNull(payment.statusBeforePayment)
    }

    @Test
    fun `a subscription whose record is divergent is unavailable and isn't reminded`() = withDays {
        val now = (START + DAY / 2uL).toLong()

        fun subscribed(isDivergent: Boolean) = incoming(
            status = RecurringRequestStatus.SUBSCRIBED,
            paid = emptyList(),
            nowMs = now,
            acceptedAtMs = 0L,
            isDivergent = isDivergent,
        )
        val statusOnly = incoming(RecurringRequestStatus.DIVERGENT, emptyList(), now, acceptedAtMs = 0L)

        assertEquals(false, subscribed(isDivergent = false).toSubscription()?.isUnavailable)
        assertFalse(subscribed(isDivergent = false).duePayments().single().isContradictory)
        // Paykit keeps the status of one that was accepted.
        for (divergent in listOf(subscribed(isDivergent = true), statusOnly)) {
            assertEquals(true, divergent.toSubscription()?.isUnavailable)
            assertEquals(listOf(PaykitIncomingRequest.Status.UNAVAILABLE), divergent.duePayments().map { it.status })
            assertTrue(divergent.duePayments().single().isContradictory)
            assertTrue(PaykitSubscriptionReminders.reminders(listOf(divergent), now).isEmpty())
            assertTrue(divergent.isRunning)
        }
    }

    @Test
    fun `an ended subscription whose record is divergent is over, and none of its unpaid periods is asked for`() =
        withDays {
            val now = (START + 2uL * DAY + DAY / 2uL).toLong()

            val ended = incoming(
                status = RecurringRequestStatus.ENDED,
                paid = listOf(day(0uL)),
                nowMs = now,
                acceptedAtMs = 0L,
                attempted = setOf(day(1uL)),
                isDivergent = true,
            )

            assertFalse(ended.isRunning)
            assertEquals(PaykitSubscription.State.ENDED, ended.toSubscription()?.state)
            assertEquals(false, ended.toSubscription()?.isUnavailable)
            assertEquals(listOf(day(0uL)), ended.paidPayments().map { it.period })
            // The one a payment may have gone out for stays, the one after it doesn't.
            assertEquals(
                listOf(day(1uL) to PaykitIncomingRequest.Status.BEING_PAID),
                ended.duePayments().map { it.period to it.status },
            )
            assertTrue(ended.duePayments().single().isContradictory)
        }

    @Test
    fun `an ended subscription's unpaid periods stay due, a canceled one's don't`() = withDays {
        val now = (START + DAY + DAY / 2uL).toLong()

        val ended = incoming(RecurringRequestStatus.ENDED, listOf(day(0uL)), now, acceptedAtMs = 0L)
        val cancelled = incoming(RecurringRequestStatus.CANCELLED, listOf(day(0uL)), now, acceptedAtMs = 0L)
        val held = incoming(RecurringRequestStatus.HELD, listOf(day(0uL)), now, acceptedAtMs = 0L)

        assertFalse(ended.isRunning)
        assertEquals(listOf(PaykitIncomingRequest.Status.PAYABLE), ended.duePayments().map { it.status })
        assertTrue(cancelled.duePayments().isEmpty())
        assertEquals(listOf(PaykitIncomingRequest.Status.HELD), held.duePayments().map { it.status })
    }

    @Test
    fun `a cancel is unrecorded only until Paykit names who canceled the subscription`() = withDays {
        val now = START.toLong()
        fun isUnrecorded(status: RecurringRequestStatus, stoppedBy: StoppedBy? = null) =
            incoming(status, emptyList(), now, stoppedBy = stoppedBy).toSubscription()?.isCancelUnrecorded

        assertEquals(true, isUnrecorded(RecurringRequestStatus.CANCELLED))
        for (stoppedBy in StoppedBy.entries) {
            assertEquals(false, isUnrecorded(RecurringRequestStatus.CANCELLED, stoppedBy), "$stoppedBy")
        }
        for (status in listOf(RecurringRequestStatus.SUBSCRIBED, RecurringRequestStatus.REJECTED)) {
            assertEquals(false, isUnrecorded(status), "$status")
        }
    }

    @Test
    fun `a canceled subscription runs until its last paid period ends`() = withDays {
        val now = (START + DAY / 2uL).toLong()
        val end = day(0uL).toPaykitBillingPeriod().endsAt
        fun PaykitIncomingRequest.runs(at: Instant) = toSubscription()?.runsUntilPaidThrough(at)

        val paid = incoming(RecurringRequestStatus.CANCELLED, listOf(day(0uL)), now)
        val unpaid = incoming(RecurringRequestStatus.CANCELLED, emptyList(), now)
        val declined = incoming(RecurringRequestStatus.REJECTED, emptyList(), now)

        assertFalse(paid.isRunning)
        assertEquals(end, paid.toSubscription()?.canceledPaidThrough())
        assertEquals(true, paid.runs(end - 1.milliseconds))
        assertEquals(false, paid.runs(end))
        assertEquals(false, unpaid.runs(Instant.fromEpochMilliseconds(now)))
        assertEquals(false, declined.runs(Instant.fromEpochMilliseconds(now)))
        // Nothing more is asked for it.
        assertTrue(paid.duePayments().isEmpty())
        assertEquals(listOf(day(0uL)), paid.paidPayments().map { it.period })
        assertTrue(PaykitSubscriptionReminders.reminders(listOf(paid), now).isEmpty())
    }

    @Test
    fun `a subscription tells of the payment a key names, also once that is paid or past its deadline`() = withDays {
        val now = (START + 2uL * DAY + DAY / 2uL).toLong()
        fun subscription(status: RecurringRequestStatus = RecurringRequestStatus.SUBSCRIBED) =
            incoming(status, listOf(day(1uL)), now, acceptedAtMs = 0L)
        val open = subscription()
        fun PaykitIncomingRequest.statusOf(number: ULong) = payment(PaykitIncomingRequest.key(id, day(number)))?.status

        assertEquals(PaykitIncomingRequest.Status.PAYABLE, open.statusOf(0uL))
        assertEquals(PaykitIncomingRequest.Status.PAID, open.statusOf(1uL))
        assertNull(open.payment(open.key))
        assertNull(open.payment("other:${day(1uL).startsAt}"))

        val past = open.copy(duePeriods = emptyList(), periodDeadlineS = 60uL)
            .payment(PaykitIncomingRequest.key(open.id, day(0uL)))
        assertEquals(PaykitIncomingRequest.Status.UNAVAILABLE, past?.status)
        assertEquals((day(0uL).startsAt + 60_000uL).toLong(), past?.expiresAtMs)
        assertEquals(PaykitIncomingRequest.key(open.id, day(0uL)), past?.key)

        val cancelled = subscription(RecurringRequestStatus.CANCELLED)
        assertEquals(PaykitIncomingRequest.Status.PAID, cancelled.statusOf(1uL))
        assertEquals(PaykitIncomingRequest.Status.UNAVAILABLE, cancelled.statusOf(2uL))
    }

    @Test
    fun `day week month and year are supported but minute and hour are not`() = withDays {
        val now = (START + DAY).toLong()

        RecurrenceUnit.entries.forEach {
            val isSupported = it != RecurrenceUnit.MINUTE && it != RecurrenceUnit.HOUR
            val periods = PaykitBillingPeriods.through(recurrence.copy(unit = it), sinceMs = 0L, nowMs = now)

            assertEquals(isSupported, periods.isNotEmpty(), "$it")
        }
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
        on { isPaykitSwitchOn } doAnswer { paykitEnabled }
    }
    private val reminders = PaykitSubscriptionReminders(
        settingsStore = settingsStore,
        workManager = { workManager },
        areNotificationsEnabled = { true },
        arePaymentsAvailable = true,
    )

    @Test
    fun `scheduling replaces the reminders with one unique work per upcoming period`() = withDays {
        runTest {
            val running = incoming(RecurringRequestStatus.SUBSCRIBED, emptyList(), START.toLong())

            reminders.schedule(listOf(running), START.toLong())

            val works = argumentCaptor<OneTimeWorkRequest>()
            val order = inOrder(workManager)
            order.verify(workManager).cancelAllWorkByTag(PaykitSubscriptionReminders.WORK_TAG)
            order.verify(workManager).enqueueUniqueWork(
                eq("paykit-subscription-${running.key}@${day(1uL).startsAt}"),
                eq(ExistingWorkPolicy.REPLACE),
                works.capture(),
            )
            val work = works.firstValue.workSpec
            assertEquals(day(1uL).startsAt.toLong(), work.input.getLong(PaykitSubscriptionReminders.KEY_DUE_AT, 0L))
            assertEquals(DAY.toLong(), work.initialDelay)
            // The tap opens the payment that is due then.
            val due = incoming(RecurringRequestStatus.SUBSCRIBED, emptyList(), day(1uL).startsAt.toLong())
            assertEquals(due.duePayments().single().key, work.input.getString(PaykitSubscriptionReminders.KEY_PAYMENT))
        }
    }

    @Test
    fun `a pass that changes nothing leaves the reminders alone, and a period that began keeps its own`() = withDays {
        runTest {
            val now = START.toLong()
            val running = incoming(RecurringRequestStatus.SUBSCRIBED, listOf(day(0uL)), now)
            reminders.schedule(listOf(running), now)
            clearInvocations(workManager)

            reminders.schedule(listOf(running), now)
            verifyNoInteractions(workManager)

            // The second day began: its reminder may still be about to run, and one more fits at the end.
            val later = (START + DAY + 1uL).toLong()
            val due = incoming(RecurringRequestStatus.SUBSCRIBED, listOf(day(0uL)), later, acceptedAtMs = now)
            reminders.schedule(listOf(due), later)
            verify(workManager).enqueueUniqueWork(any<String>(), any(), any<OneTimeWorkRequest>())
            verify(workManager, never()).cancelUniqueWork(any())
            clearInvocations(workManager)

            // Paid, it needs none any more.
            val paid = listOf(day(0uL), day(1uL))
            reminders.schedule(listOf(incoming(RecurringRequestStatus.SUBSCRIBED, paid, later)), later)
            verify(workManager).cancelUniqueWork("paykit-subscription-${running.key}@${day(1uL).startsAt}")
        }
    }

    @Test
    fun `a reminder an earlier process left stays only while its period is due`() = withDays {
        runTest {
            val later = (START + DAY + 1uL).toLong()
            val due = incoming(RecurringRequestStatus.SUBSCRIBED, listOf(day(0uL)), later, acceptedAtMs = 0L)
            fun name(index: ULong) = "paykit-subscription-${due.key}@${day(index).startsAt}"
            val infos = listOf(name(0uL), name(1uL), name(2uL)).map {
                WorkInfo(UUID.randomUUID(), WorkInfo.State.ENQUEUED, setOf(PaykitSubscriptionReminders.WORK_TAG, it))
            }
            val done = setOf(PaykitSubscriptionReminders.WORK_TAG, "paykit-subscription-done")
            val ran = WorkInfo(UUID.randomUUID(), WorkInfo.State.SUCCEEDED, done)
            whenever(workManager.getWorkInfosByTagFlow(PaykitSubscriptionReminders.WORK_TAG))
                .thenReturn(flowOf(infos + ran))

            reminders.schedule(listOf(due), later)

            verify(workManager, never()).cancelAllWorkByTag(any())
            verify(workManager, never()).cancelUniqueWork(name(1uL))
            verify(workManager).cancelUniqueWork(name(0uL))
            verify(workManager, never()).enqueueUniqueWork(eq(name(1uL)), any(), any<OneTimeWorkRequest>())
            val works = argumentCaptor<OneTimeWorkRequest>()
            verify(workManager).enqueueUniqueWork(eq(name(2uL)), eq(ExistingWorkPolicy.REPLACE), works.capture())
            assertTrue(name(2uL) in works.firstValue.tags)
        }
    }

    @Test
    fun `a reminder says until when its period can be paid`() = withDays {
        val now = START.toLong()
        val running = incoming(RecurringRequestStatus.SUBSCRIBED, emptyList(), now)

        val open = PaykitSubscriptionReminders.reminders(listOf(running), now).first()
        val limited = PaykitSubscriptionReminders.reminders(listOf(running.copy(periodDeadlineS = 60uL)), now).first()

        assertNull(open.untilMs)
        assertEquals((day(1uL).startsAt + 60_000uL).toLong(), limited.untilMs)
    }

    @Test
    fun `a subscription that ended loses its reminders, but not that of a period still due`() = withDays {
        runTest {
            val now = START.toLong()
            val running = incoming(RecurringRequestStatus.SUBSCRIBED, emptyList(), now)
            reminders.schedule(listOf(running), now)

            reminders.schedule(listOf(incoming(RecurringRequestStatus.CANCELLED, emptyList(), now)), now)

            verify(workManager, times(PaykitSubscriptionReminders.MAX_REMINDERS)).cancelUniqueWork(any())

            reminders.schedule(listOf(running), now)
            clearInvocations(workManager)
            val later = (START + DAY + 1uL).toLong()
            val ended = incoming(RecurringRequestStatus.ENDED, emptyList(), later, acceptedAtMs = now)
            reminders.schedule(listOf(ended), later)

            verify(workManager, times(PaykitSubscriptionReminders.MAX_REMINDERS - 1)).cancelUniqueWork(any())
            verify(workManager, never())
                .cancelUniqueWork("paykit-subscription-${running.key}@${day(1uL).startsAt}")
        }
    }

    @Test
    fun `a subscription Paykit pays nothing of loses its reminders`() = withDays {
        runTest {
            val now = START.toLong()
            reminders.schedule(listOf(incoming(RecurringRequestStatus.SUBSCRIBED, emptyList(), now)), now)

            reminders.schedule(listOf(incoming(RecurringRequestStatus.DIVERGENT, emptyList(), now)), now)

            verify(workManager, times(PaykitSubscriptionReminders.MAX_REMINDERS)).cancelUniqueWork(any())
        }
    }

    @Test
    fun `a wake takes only the reminders of what ended or was paid, also those an earlier process left`() = withDays {
        runTest {
            val later = (START + DAY + 1uL).toLong()
            val running = incoming(RecurringRequestStatus.SUBSCRIBED, listOf(day(0uL)), later, acceptedAtMs = 0L)
            fun name(index: ULong) = "paykit-subscription-${running.key}@${day(index).startsAt}"
            val names = listOf(name(0uL), name(1uL), name(2uL))
            whenever(workManager.getWorkInfosByTagFlow(PaykitSubscriptionReminders.WORK_TAG)).thenReturn(
                flowOf(
                    names.map {
                        val tags = setOf(PaykitSubscriptionReminders.WORK_TAG, it)
                        WorkInfo(UUID.randomUUID(), WorkInfo.State.ENQUEUED, tags)
                    },
                ),
            )

            // Another subscription can't be read, and it can be this one.
            reminders.removeEnded(emptyList(), hasAll = false)
            verify(workManager, never()).cancelUniqueWork(any())

            reminders.removeEnded(listOf(running), hasAll = false)
            verify(workManager).cancelUniqueWork(any())
            verify(workManager).cancelUniqueWork(name(0uL))

            // Its last period stays due after its end.
            val ended = incoming(RecurringRequestStatus.ENDED, listOf(day(0uL)), later, acceptedAtMs = 0L)
            reminders.removeEnded(listOf(ended), hasAll = true)
            verify(workManager).cancelUniqueWork(name(2uL))
            verify(workManager, never()).cancelUniqueWork(name(1uL))

            val cancelled = incoming(RecurringRequestStatus.CANCELLED, emptyList(), later)
            reminders.removeEnded(listOf(cancelled), hasAll = false)
            names.forEach { verify(workManager, atLeastOnce()).cancelUniqueWork(it) }

            verify(workManager, never()).cancelAllWorkByTag(any())
            verify(workManager, never()).enqueueUniqueWork(any<String>(), any(), any<OneTimeWorkRequest>())

            clearInvocations(workManager)
            reminders.removeEnded(emptyList(), hasAll = true)
            names.forEach { verify(workManager).cancelUniqueWork(it) }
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
    fun `the first pass after a removal schedules every reminder again`() = withDays {
        runTest {
            val running = incoming(RecurringRequestStatus.SUBSCRIBED, emptyList(), START.toLong())
            reminders.reschedule { listOf(running) }

            reminders.removeAll()
            reminders.reschedule { listOf(running) }

            verify(workManager, times(2 * PaykitSubscriptionReminders.MAX_REMINDERS)).enqueueUniqueWork(
                any<String>(),
                eq(ExistingWorkPolicy.REPLACE),
                any<OneTimeWorkRequest>(),
            )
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

            val all = PaykitSubscriptionReminders.MAX_REMINDERS
            inOrder(workManager) {
                verify(workManager, times(all)).enqueueUniqueWork(any<String>(), any(), any<OneTimeWorkRequest>())
                verify(workManager, times(all)).cancelUniqueWork(any())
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
            verify(workManager, times(PaykitSubscriptionReminders.MAX_REMINDERS)).enqueueUniqueWork(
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
        acceptedAtMs: Long = nowMs,
        attempted: Set<BillingPeriod> = emptySet(),
        mayBePaid: List<BillingPeriod> = emptyList(),
        beingPaid: List<BillingPeriod> = emptyList(),
        isDivergent: Boolean = false,
        stoppedBy: StoppedBy? = null,
    ) =
        PaykitIncomingRequest.from(
            RecurringRequest(
                id = RequestId(ByteArray(32) { 1 }, ByteArray(32) { 2 }),
                record = ByteArray(0),
                amount = PaykitBitcoin.amount(1_000uL),
                paymentReference = "",
                label = "Gym",
                proposalExpiresAtMs = proposalExpiresAt,
                createdAtMs = 0uL,
                acceptanceCreatedAtMs = acceptedAtMs.toULong().takeUnless { status in UNANSWERED },
                periodDeadlineS = null,
                acceptedEndpointIdentifiers = null,
                conversion = null,
                metadataJson = null,
                status = status,
                stopReason = null,
                stoppedBy = stoppedBy,
                held = null,
                manualOnly = true,
                divergent = isDivergent,
                receipt = null,
                recurrence = recurrence,
                destination = RequestDestination.Any,
                perPeriodEndpoints = false,
                periods = paid.map { periodView(it, isPaid = true) } +
                    mayBePaid.map { periodView(it, isPaid = false) } +
                    beingPaid.map { periodView(it, isPaid = false).copy(beingPaidHere = true) },
            ),
            payee = "payee",
            nowMs = nowMs,
            attempted = attempted,
        )

    private fun periodView(period: BillingPeriod, isPaid: Boolean) = PeriodView(
        record = ByteArray(0),
        billingPeriod = period,
        details = emptyList(),
        paid = isPaid,
        recordUnread = false,
        mayBePaid = !isPaid,
        beingPaidHere = false,
        credited = false,
        receipt = null,
        allowance = null,
        proofJson = null,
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
