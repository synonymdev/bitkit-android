package to.bitkit.services.paykit

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.ext.nowMillis
import to.bitkit.ui.EXTRA_PAYKIT_PAYMENT
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class PaykitSubscriptionReminderWorkerTest {
    companion object {
        private const val PAYMENT = "payee:hash@1"
    }

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val notifications = shadowOf(context.getSystemService(NotificationManager::class.java))

    // Reminders come without the push relay as well.
    private val reminders = PaykitRequestNotifications(context, isEnabled = false)

    @Test
    fun `worker defers a reminder when clock is before the billing period`() = runTest {
        val worker = worker(dueAtMs = nowMillis() + 7.days.inWholeMilliseconds)

        assertEquals(ListenableWorker.Result.retry(), worker.doWork())
        assertTrue(notifications.allNotifications.isEmpty())
    }

    @Test
    fun `worker notifies once the billing period starts, and the tap names its payment`() = runTest {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

        assertEquals(ListenableWorker.Result.success(), worker(dueAtMs = nowMillis() - 1).doWork())

        val tap = shadowOf(notifications.allNotifications.single().contentIntent).savedIntent
        assertEquals(PAYMENT, tap.getStringExtra(EXTRA_PAYKIT_PAYMENT))
        assertEquals(setOf(PAYMENT), reminders.posted())
        // It leaves with the identity it is for.
        PaykitRequestNotifications(context, isEnabled = true).clear()
        assertTrue(notifications.allNotifications.isEmpty())
    }

    @Test
    fun `worker posts nothing once the billing period can't be paid any more`() = runTest {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

        val worker = worker(dueAtMs = nowMillis() - 2, payableUntilMs = nowMillis() - 1)

        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        assertTrue(notifications.allNotifications.isEmpty())
    }

    @Test
    fun `worker posts nothing once notifications are off`() = runTest {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

        val worker = worker(dueAtMs = nowMillis() - 1, isGranted = false)

        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        assertTrue(notifications.allNotifications.isEmpty())
    }

    @Test
    fun `worker posts nothing once paykit is off`() = runTest {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

        val worker = worker(dueAtMs = nowMillis() - 1, isSwitchOn = false)

        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        assertTrue(notifications.allNotifications.isEmpty())
    }

    private fun worker(
        dueAtMs: Long,
        payableUntilMs: Long = Long.MAX_VALUE,
        isGranted: Boolean = true,
        isSwitchOn: Boolean = true,
    ) = PaykitSubscriptionReminderWorker(
        appContext = context,
        params = mock<WorkerParameters> {
            on { inputData } doReturn workDataOf(
                PaykitSubscriptionReminders.KEY_DUE_AT to dueAtMs,
                PaykitSubscriptionReminders.KEY_PAYABLE_UNTIL to payableUntilMs,
                PaykitSubscriptionReminders.KEY_PAYMENT to PAYMENT,
            )
        },
        settingsStore = mock<SettingsStore> {
            on { data } doReturn flowOf(SettingsData(notificationsGranted = isGranted))
            on { isPaykitSwitchOn } doReturn flowOf(isSwitchOn)
        },
        notifications = reminders,
    )
}
