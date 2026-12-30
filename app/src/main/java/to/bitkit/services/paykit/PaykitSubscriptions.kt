package to.bitkit.services.paykit

import android.content.Context
import androidx.core.os.bundleOf
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.synonym.paykit.BillingPeriod
import com.synonym.paykit.Recurrence
import com.synonym.paykit.RecurrenceUnit
import com.synonym.paykit.billingPeriodAt
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import to.bitkit.App
import to.bitkit.R
import to.bitkit.data.SettingsStore
import to.bitkit.ext.nowMillis
import to.bitkit.ext.runSuspendCatching
import to.bitkit.flags.PaykitFeatureFlags
import to.bitkit.ui.EXTRA_PAYKIT_PAYMENT
import to.bitkit.ui.areNotificationsEnabled
import to.bitkit.ui.pushNotification
import to.bitkit.utils.Logger
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** How often a subscription Bitkit proposes asks for a payment. */
@Serializable
enum class SubscriptionFrequency(val unit: RecurrenceUnit) {
    DAILY(RecurrenceUnit.DAY),
    WEEKLY(RecurrenceUnit.WEEK),
    MONTHLY(RecurrenceUnit.MONTH),
    YEARLY(RecurrenceUnit.YEAR),
    ;

    /** Periods of one unit, the first starting at [startMs]. */
    fun recurrence(startMs: Long): Recurrence {
        val ms = startMs.coerceAtLeast(0).toULong()
        return Recurrence(every = 1uL, unit = unit, anchor = ms, startsAt = ms, endsAt = null)
    }
}

/** The Billing Periods of a recurring request, all from Paykit's `billingPeriodAt`. */
object PaykitBillingPeriods {
    // Bitkit offers no subscription due more often than daily, whose periods would add up without end.
    private val UNSUPPORTED = setOf(RecurrenceUnit.MINUTE, RecurrenceUnit.HOUR)

    /** The periods that started by [nowMs], oldest first, from the one running at [sinceMs] on. */
    fun through(recurrence: Recurrence, sinceMs: Long, nowMs: Long): List<BillingPeriod> {
        if (recurrence.unit in UNSUPPORTED) return emptyList()
        val now = nowMs.coerceAtLeast(0).toULong()
        return from(recurrence, maxOf(sinceMs.coerceAtLeast(0).toULong(), recurrence.startsAt))
            .takeWhile { it.startsAt <= now }
            .toList()
    }

    /**
     * The periods after [nowMs] that aren't in [paid], nearest first: while the recurrence hasn't started, from its
     * first period. None once the recurrence has ended.
     */
    fun upcoming(recurrence: Recurrence, paid: List<BillingPeriod>, nowMs: Long): Sequence<BillingPeriod> {
        if (recurrence.unit in UNSUPPORTED) return emptySequence()
        val now = nowMs.coerceAtLeast(0).toULong()
        val start = if (now < recurrence.startsAt) recurrence.startsAt else at(recurrence, now)?.endsAt
        return start?.let { from(recurrence, it) }.orEmpty().filter { it !in paid }
    }

    // A period that doesn't move forward would go on for good.
    private fun from(recurrence: Recurrence, atMs: ULong): Sequence<BillingPeriod> =
        generateSequence(at(recurrence, atMs)) { period ->
            at(recurrence, period.endsAt)?.takeIf { it.startsAt > period.startsAt }
        }

    /** The period containing [atMs], null outside the recurrence. */
    fun at(recurrence: Recurrence, atMs: ULong): BillingPeriod? =
        runCatching { billingPeriodAt(recurrence, atMs) }.getOrNull()
}

/**
 * Nothing pays a subscription by itself, so each of the next Billing Periods gets a local notification when it starts,
 * also while Bitkit isn't opened for months, and a tap opens that period's payment. The schedule follows the requests
 * after each `receive`.
 */
@Singleton
class PaykitSubscriptionReminders internal constructor(
    private val settingsStore: SettingsStore,
    private val workManager: () -> WorkManager,
    private val areNotificationsEnabled: () -> Boolean,
    private val arePaymentsAvailable: Boolean = PaykitFeatureFlags.arePaymentsAvailable,
) {
    @Inject
    constructor(@ApplicationContext context: Context, settingsStore: SettingsStore) : this(
        settingsStore = settingsStore,
        workManager = { WorkManager.getInstance(context) },
        areNotificationsEnabled = { context.areNotificationsEnabled() },
    )

    companion object {
        private const val TAG = "PaykitSubscriptionReminders"
        const val WORK_TAG = "paykit-subscription-reminders"
        private const val WORK_PREFIX = "paykit-subscription-"
        const val KEY_DUE_AT = "dueAtMs"
        const val KEY_PAYABLE_UNTIL = "payableUntilMs"
        const val KEY_PAYMENT = "paymentKey"
        const val MAX_REMINDERS = 32

        /** The next [MAX_REMINDERS] periods of all renewing subscriptions that aren't paid yet, each at its start. */
        fun reminders(requests: List<PaykitIncomingRequest>, nowMs: Long): List<Reminder> = requests
            .filter { it.isRenewing }
            .flatMap { subscription ->
                val recurrence = subscription.recurrence ?: return@flatMap emptyList()
                PaykitBillingPeriods.upcoming(recurrence, subscription.paidPeriods, nowMs).take(MAX_REMINDERS)
                    .map { reminder(subscription, it) }
                    .toList()
            }
            .sortedBy { it.atMs }
            .take(MAX_REMINDERS)

        private fun reminder(subscription: PaykitIncomingRequest, period: BillingPeriod) = Reminder(
            paymentKey = PaykitIncomingRequest.key(subscription.id, period),
            atMs = period.startsAt.toLong(),
            untilMs = PaykitIncomingRequest.payableUntilMs(period, subscription.periodDeadlineS),
        )
    }

    /** [paymentKey] names the due payment the reminder opens, which can be paid until [untilMs] when that is set. */
    data class Reminder(val paymentKey: String, val atMs: Long, val untilMs: Long?) {
        val name: String get() = WORK_PREFIX + paymentKey
    }

    // One schedule at a time, so two never interleave their removal and enqueues.
    private val mutex = Mutex()

    // Held across a removal and across each enqueue's generation check, so no enqueue lands after a removal.
    private val lock = Any()

    // The reminders this process enqueued, so a pass changes only what is new or gone; null before the first.
    private var enqueued: Set<String>? = null

    // Moved on by every removal and reschedule, so a schedule that began before it enqueues nothing after it.
    private var generation = 0L

    /** Makes the pending subscription reminders [requests]' ones, when the user allows notifications. */
    suspend fun schedule(
        requests: List<PaykitIncomingRequest>,
        nowMs: Long = nowMillis(),
        expected: Long? = null,
    ) = mutex.withLock { scheduleLocked(requests, nowMs, expected) }

    private suspend fun scheduleLocked(requests: List<PaykitIncomingRequest>, nowMs: Long, expected: Long?) {
        // A removal or newer reschedule since [requests] were read leaves them unscheduled: they may be stale or a
        // signed-out identity's.
        val (before, isFirst) = synchronized(lock) {
            if (expected != null && expected != generation) return
            generation to (enqueued == null)
        }
        val isEnabled = arePaymentsAvailable && PaykitFeatureFlags.isUiEnabled(settingsStore.isPaykitSwitchOn.first())
        // Bitkit's notification setting and the system's both allow them.
        val isAllowed = settingsStore.data.first().notificationsGranted && areNotificationsEnabled()
        val wanted = if (isEnabled && isAllowed) reminders(requests, nowMs) else emptyList()
        // A period that began since keeps its reminder, which may still be about to run.
        val due = requests.filter { isEnabled && isAllowed && it.isRenewing }
            .flatMap { subscription -> subscription.duePeriods.map { reminder(subscription, it).name } }
        val left = if (isFirst) waiting() else null
        // Changes them only once its reads are done, so a failed or cancelled read leaves them as they were.
        synchronized(lock) {
            if (generation != before) return
            // Those an earlier process left are enqueued anew, except one that is due.
            val known = left ?: enqueued.orEmpty()
            val kept = known intersect (if (left == null) wanted.map { it.name } + due else due).toSet()
            if (left != null && kept.isEmpty()) cancelAll() else known.minus(kept).forEach(::cancel)
            val added = wanted.filter { it.name !in kept }.filter { enqueue(it, nowMs) }.map { it.name }
            enqueued = kept + added
        }
    }

    // The reminders that haven't run yet, also those an earlier process enqueued.
    private suspend fun waiting(): Set<String> = runSuspendCatching {
        workManager().getWorkInfosByTagFlow(WORK_TAG).first().filterNot { it.state.isFinished }
            .flatMapTo(mutableSetOf()) { info -> info.tags.filter { it.startsWith(WORK_PREFIX) && it != WORK_TAG } }
    }.onFailure {
        Logger.warn("Failed to read the subscription reminders", it, context = TAG)
    }.getOrDefault(emptySet())

    private fun enqueue(reminder: Reminder, nowMs: Long): Boolean {
        val work = OneTimeWorkRequestBuilder<PaykitSubscriptionReminderWorker>()
            .setInitialDelay(reminder.atMs - nowMs, TimeUnit.MILLISECONDS)
            .setInputData(
                workDataOf(
                    KEY_DUE_AT to reminder.atMs,
                    KEY_PAYABLE_UNTIL to (reminder.untilMs ?: Long.MAX_VALUE),
                    KEY_PAYMENT to reminder.paymentKey,
                )
            )
            .addTag(WORK_TAG)
            .addTag(reminder.name)
            .build()
        return runCatching { workManager().enqueueUniqueWork(reminder.name, ExistingWorkPolicy.REPLACE, work) }
            .onFailure { Logger.warn("Failed to schedule subscription reminder '${reminder.name}'", it, context = TAG) }
            .isSuccess
    }

    private fun cancel(name: String) {
        runCatching { workManager().cancelUniqueWork(name) }
            .onFailure { Logger.warn("Failed to remove subscription reminder '$name'", it, context = TAG) }
    }

    /**
     * Reads [requests] under the lock and schedules their reminders, unless they were removed or a newer reschedule
     * began meanwhile: only the newest read schedules.
     */
    suspend fun reschedule(requests: suspend () -> List<PaykitIncomingRequest>) = mutex.withLock {
        val before = synchronized(lock) { generation }
        val read = requests()
        // Moved on only once the read succeeded, so a failed or cancelled one never voids a schedule under way.
        val expected = synchronized(lock) {
            if (generation != before) return@withLock
            ++generation
        }
        scheduleLocked(read, nowMillis(), expected)
    }

    /** Turning notifications off removes the reminders, and turning them on schedules [requests]' again. */
    suspend fun followNotifications(requests: suspend () -> List<PaykitIncomingRequest>) {
        settingsStore.data.map { it.notificationsGranted }.distinctUntilChanged().drop(1).collect { isGranted ->
            // One failed read leaves the setting followed for the next change.
            runSuspendCatching { if (isGranted) reschedule(requests) else removeAll() }
                .onFailure { Logger.warn("Failed to follow the notification setting", it, context = TAG) }
        }
    }

    /**
     * Removes the reminders of what [requests], all there are, show as ended or paid. It schedules none, so a wallet
     * that is open for a moment alone can do it.
     */
    suspend fun removeEnded(requests: List<PaykitIncomingRequest>) = mutex.withLock {
        val before = synchronized(lock) { generation }
        val renewing = requests.filter { it.isRenewing }
        val ended = waiting().filterNot { name ->
            val payment = name.removePrefix(WORK_PREFIX)
            renewing.any { subscription ->
                PaykitIncomingRequest.isOf(payment, PaykitIncomingRequest.key(subscription.id)) &&
                    subscription.paidPeriods.none { PaykitIncomingRequest.key(subscription.id, it) == payment }
            }
        }
        synchronized(lock) {
            if (generation != before) return@withLock
            ended.forEach(::cancel)
            enqueued = enqueued?.minus(ended.toSet())
        }
    }

    /** A close of the wallet takes the identity's reminders with it, and those of a schedule under way. */
    fun removeAll() = synchronized(lock) {
        generation++
        cancelAll()
    }

    private fun cancelAll() {
        enqueued = null
        runCatching { workManager().cancelAllWorkByTag(WORK_TAG) }
            .onFailure { Logger.warn("Failed to remove subscription reminders", it, context = TAG) }
    }
}

/** Posts a subscription reminder; a tap opens its payment once the wallet is unlocked. */
@HiltWorker
class PaykitSubscriptionReminderWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val settingsStore: SettingsStore,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        // A clock moved back since scheduling runs the work early: it waits, retrying, for the billing boundary.
        if (nowMillis() < inputData.getLong(PaykitSubscriptionReminders.KEY_DUE_AT, 0L)) return Result.retry()
        // Run late, as after days with the phone off, it reminds of nothing that can't be paid any more.
        if (nowMillis() >= inputData.getLong(PaykitSubscriptionReminders.KEY_PAYABLE_UNTIL, Long.MAX_VALUE)) {
            return Result.success()
        }
        // On screen, the subscriptions already show the due period.
        if (App.currentActivity?.hasStartedActivity == true) return Result.success()
        // Notifications or Paykit turned off while the wallet was closed leave a reminder queued: it posts nothing.
        if (!settingsStore.data.first().notificationsGranted) return Result.success()
        if (!PaykitFeatureFlags.isUiEnabled(settingsStore.isPaykitSwitchOn.first())) return Result.success()
        applicationContext.pushNotification(
            title = applicationContext.getString(R.string.subscriptions__payment_due_title),
            text = applicationContext.getString(R.string.subscriptions__payment_due_description),
            extras = bundleOf(
                EXTRA_PAYKIT_PAYMENT to inputData.getString(PaykitSubscriptionReminders.KEY_PAYMENT),
            ),
            tag = PaykitRequestNotifications.IDENTITY_TAG,
        )
        return Result.success()
    }
}
