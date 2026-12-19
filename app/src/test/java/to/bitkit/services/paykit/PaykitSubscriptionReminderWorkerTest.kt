package to.bitkit.services.paykit

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import to.bitkit.App
import to.bitkit.CurrentActivity
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.ext.nowMillis
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class PaykitSubscriptionReminderWorkerTest : BaseUnitTest() {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val settingsStore = mock<SettingsStore>()
    private val notifications get() = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        App.currentActivity = null
    }

    @After
    fun tearDown() {
        App.currentActivity = null
    }

    private fun worker(notificationsGranted: Boolean, dueAtMs: Long = nowMillis()): PaykitSubscriptionReminderWorker {
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData(notificationsGranted = notificationsGranted)))
        val params = mock<WorkerParameters>()
        whenever(params.inputData).thenReturn(workDataOf(PaykitSubscriptionReminders.KEY_DUE_AT to dueAtMs))
        return PaykitSubscriptionReminderWorker(app, params, settingsStore)
    }

    @Test
    fun `posts the reminder in the background with notifications on`() = test {
        val result = worker(notificationsGranted = true).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(1, notifications.size)
    }

    @Test
    fun `posts nothing once notifications are turned off`() = test {
        val result = worker(notificationsGranted = false).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(0, notifications.size)
    }

    @Test
    fun `waits for the billing boundary when the clock moved back`() = test {
        val result = worker(notificationsGranted = true, dueAtMs = nowMillis() + 60_000L).doWork()

        assertEquals(ListenableWorker.Result.retry(), result)
        assertEquals(0, notifications.size)
    }

    @Test
    fun `posts nothing while the app is on screen`() = test {
        App.currentActivity = CurrentActivity().also { it.onActivityStarted(mock<Activity>()) }

        val result = worker(notificationsGranted = true).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(0, notifications.size)
    }
}
