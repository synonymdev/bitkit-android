package to.bitkit.services.paykit

import android.content.Context
import androidx.core.content.edit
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import to.bitkit.App
import to.bitkit.R
import to.bitkit.data.SettingsStore
import to.bitkit.data.backup.PaykitLegacyBackupStore
import to.bitkit.ext.nowMillis
import to.bitkit.ext.runSuspendCatching
import to.bitkit.flags.PaykitFeatureFlags
import to.bitkit.models.PaykitPaymentStateBackup
import to.bitkit.ui.EXTRA_PAYKIT_SUBSCRIPTION_DUE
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
    /**
     * The first period after [nowMs] that isn't in [paid]: while the recurrence hasn't started, its first period.
     * Null once the recurrence has ended.
     */
    fun next(recurrence: Recurrence, paid: List<BillingPeriod>, nowMs: Long): BillingPeriod? {
        val now = nowMs.coerceAtLeast(0).toULong()
        var next = if (now < recurrence.startsAt) {
            at(recurrence, recurrence.startsAt)
        } else {
            at(recurrence, now)?.let { at(recurrence, it.endsAt) }
        }
        while (next != null && next in paid) {
            // A period that doesn't move forward would loop for good.
            val startsAt = next.startsAt
            next = at(recurrence, next.endsAt)?.takeIf { it.startsAt > startsAt }
        }
        return next
    }

    private fun at(recurrence: Recurrence, atMs: ULong): BillingPeriod? =
        runCatching { billingPeriodAt(recurrence, atMs) }.getOrNull()
}

/**
 * Nothing pays a subscription by itself, so each subscribed request gets a local notification when its next Billing
 * Period starts, and a tap opens the subscriptions. The schedule follows the requests after each `receive`.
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

        /** One reminder per subscribed request, at the start of the first period after now that isn't paid yet. */
        fun reminders(requests: List<PaykitIncomingRequest>, nowMs: Long): List<Reminder> = requests.mapNotNull {
            val recurrence = it.recurrence?.takeIf { _ -> it.isRunning } ?: return@mapNotNull null
            val next = PaykitBillingPeriods.next(recurrence, it.paidPeriods, nowMs) ?: return@mapNotNull null
            Reminder(WORK_PREFIX + it.key, next.startsAt.toLong())
        }
    }

    data class Reminder(val name: String, val atMs: Long)

    // One schedule at a time, so two never interleave their removal and enqueues.
    private val mutex = Mutex()

    // Held across a removal and across each enqueue's generation check, so no enqueue lands after a removal.
    private val lock = Any()

    // Moved on by every removal and reschedule, so a schedule that began before it enqueues nothing after it.
    private var generation = 0L

    /** Replaces the pending subscription reminders with [requests]' ones, when the user allows notifications. */
    suspend fun schedule(
        requests: List<PaykitIncomingRequest>,
        nowMs: Long = nowMillis(),
        expected: Long? = null,
    ) = mutex.withLock { scheduleLocked(requests, nowMs, expected) }

    private suspend fun scheduleLocked(requests: List<PaykitIncomingRequest>, nowMs: Long, expected: Long?) {
        // A removal or newer reschedule since [requests] were read leaves them unscheduled: they may be stale or a
        // signed-out identity's.
        val before = synchronized(lock) {
            if (expected != null && expected != generation) return
            generation
        }
        val isEnabled = arePaymentsAvailable && PaykitFeatureFlags.isUiEnabled(settingsStore.isPaykitEnabled.first())
        // Bitkit's notification setting and the system's both allow them.
        val isAllowed = settingsStore.data.first().notificationsGranted && areNotificationsEnabled()
        // Cancels only once its reads are done, so a failed or cancelled read leaves the reminders as they were.
        val current = synchronized(lock) {
            if (generation != before) return
            cancelAll()
            generation
        }
        if (!isEnabled || !isAllowed) return
        reminders(requests, nowMs).filter { it.atMs > nowMs }.forEach {
            val work = OneTimeWorkRequestBuilder<PaykitSubscriptionReminderWorker>()
                .setInitialDelay(it.atMs - nowMs, TimeUnit.MILLISECONDS)
                .setInputData(workDataOf(KEY_DUE_AT to it.atMs))
                .addTag(WORK_TAG)
                .build()
            synchronized(lock) {
                if (generation != current) return
                runCatching { workManager().enqueueUniqueWork(it.name, ExistingWorkPolicy.REPLACE, work) }
                    .onFailure { e ->
                        Logger.warn("Failed to schedule subscription reminder '${it.name}'", e, context = TAG)
                    }
            }
        }
    }

    /**
     * Reads [requests] under the lock and schedules their reminders, unless a sign-out, wipe or shutdown removed them
     * or a newer reschedule began meanwhile: only the newest read schedules.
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

    /** A sign-out or wipe takes the identity's reminders with it, and those of a schedule under way. */
    fun removeAll() = synchronized(lock) {
        generation++
        cancelAll()
    }

    private fun cancelAll() {
        runCatching { workManager().cancelAllWorkByTag(WORK_TAG) }
            .onFailure { Logger.warn("Failed to remove subscription reminders", it, context = TAG) }
    }
}

/** Posts a subscription reminder; a tap opens the subscriptions once the wallet is unlocked. */
@HiltWorker
class PaykitSubscriptionReminderWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val settingsStore: SettingsStore,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        // A clock moved back since scheduling runs the work early: it waits, retrying, for the billing boundary.
        if (nowMillis() < inputData.getLong(PaykitSubscriptionReminders.KEY_DUE_AT, 0L)) return Result.retry()
        // On screen, the subscriptions already show the due period.
        if (App.currentActivity?.hasStartedActivity == true) return Result.success()
        // Notifications turned off while the wallet was closed leave a reminder queued: it posts nothing.
        if (!settingsStore.data.first().notificationsGranted) return Result.success()
        applicationContext.pushNotification(
            title = applicationContext.getString(R.string.subscriptions__payment_due_title),
            text = applicationContext.getString(R.string.subscriptions__payment_due_description),
            extras = bundleOf(EXTRA_PAYKIT_SUBSCRIPTION_DUE to true),
        )
        return Result.success()
    }
}

/**
 * Paykit v0.1 subscriptions and Allowances don't carry over to v0.2, so a wallet that had any tells the user once.
 * Read from the v0.1 backup fields kept on this device, never fetched for it; they stay as they are for the migration.
 */
@Singleton
class PaykitV01SubscriptionsNotice @Inject constructor(
    @ApplicationContext private val context: Context,
    private val legacyStore: PaykitLegacyBackupStore,
) {
    companion object {
        private const val PREFERENCES = "paykit-v01-subscriptions-notice"
        private const val KEY_DISMISSED = "dismissed"

        /** `subscriptions` is always written, possibly empty, and an identity may hold no grant, so only one counts. */
        fun hadSubscriptionsOrAllowances(state: PaykitPaymentStateBackup?): Boolean {
            if (state == null) return false
            if (state.subscriptions.isNotEmpty()) return true
            val byIdentity = state.allowances as? JsonObject ?: return false
            return byIdentity.values.any { identity ->
                ((identity as? JsonObject)?.get("groups") as? JsonArray)?.isNotEmpty() == true
            }
        }
    }

    private val preferences get() = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    fun shouldShow(): Boolean {
        if (preferences.getBoolean(KEY_DISMISSED, false)) return false
        val state = runCatching { legacyStore.load() }.getOrNull()?.paymentState
        return hadSubscriptionsOrAllowances(state)
    }

    fun dismiss() = preferences.edit { putBoolean(KEY_DISMISSED, true) }

    /** A wipe forgets the dismissal, so a v0.1 backup restored later tells the user again. */
    fun reset() = preferences.edit { clear() }
}
