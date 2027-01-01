package to.bitkit.androidServices

import android.Manifest
import android.app.Application
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import com.google.firebase.installations.FirebaseInstallations
import com.google.firebase.messaging.FirebaseMessaging
import dagger.hilt.android.testing.BindValue
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import dagger.hilt.android.testing.UninstallModules
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import to.bitkit.App
import to.bitkit.CurrentActivity
import to.bitkit.appwidget.AppWidgetRefreshReason
import to.bitkit.appwidget.AppWidgetRefreshScheduler
import to.bitkit.di.DbModule
import to.bitkit.di.DispatchersModule
import to.bitkit.di.ViewModelModule
import to.bitkit.services.NodeServiceFgState
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastQueueManager
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@HiltAndroidTest
@UninstallModules(DispatchersModule::class, DbModule::class, ViewModelModule::class)
@Config(application = HiltTestApplication::class, sdk = [34]) // Pin Robolectric to an SDK that supports Java 17
@RunWith(RobolectricTestRunner::class)
class LightningNodeServiceTest : BaseUnitTest() {
    companion object {
        private const val START_ID = 1
        private const val STOP_START_ID = 2
        private const val TIMEOUT_START_ID = 3
    }

    @get:Rule(order = 1)
    var hiltRule = HiltAndroidRule(this)

    @BindValue
    val nodeServiceFgState = NodeServiceFgState()

    @BindValue
    val firebaseMessaging = mock<FirebaseMessaging>()

    @BindValue
    val firebaseInstallations = mock<FirebaseInstallations>()

    @BindValue
    val toastManagerProvider = mock<(CoroutineScope) -> ToastQueueManager>()

    @BindValue
    val appWidgetRefreshScheduler = mock<AppWidgetRefreshScheduler>()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Before
    fun setUp() = runBlocking {
        hiltRule.inject()
        // Grant permissions for notifications
        val app = context as Application
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

        // Reset App.currentActivity to simulate background state
        App.currentActivity = CurrentActivity()
    }

    @After
    fun tearDown() {
        App.currentActivity = null
    }

    @Test
    fun `start action promotes data sync foreground service`() = test {
        val service = createService()
        val result = service.onStartCommand(serviceIntent(), 0, START_ID)
        testScheduler.advanceUntilIdle()

        assertEquals(Service.START_NOT_STICKY, result)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, service.foregroundServiceType)
        assertNotNull(Shadows.shadowOf(service).lastForegroundNotification)
    }

    @Test
    fun `null intent stops service`() = test {
        val service = createService()
        val result = service.onStartCommand(null, 0, START_ID)

        assertEquals(Service.START_NOT_STICKY, result)
        assertEquals(START_ID, Shadows.shadowOf(service).stopSelfId)
        assertFalse(nodeServiceFgState.isForegroundServiceRunning)
    }

    @Test
    fun `unsupported action stops service`() = test {
        val service = createService()
        val result = service.onStartCommand(serviceIntent("unsupported"), 0, START_ID)

        assertEquals(Service.START_NOT_STICKY, result)
        assertEquals(START_ID, Shadows.shadowOf(service).stopSelfId)
        assertFalse(nodeServiceFgState.isForegroundServiceRunning)
    }

    @Test
    fun `foreground promotion failure stops service`() = test {
        val service = createService()
        val shadowService = Shadows.shadowOf(service)
        shadowService.setThrowInStartForeground(RuntimeException("blocked"))

        val result = service.onStartCommand(serviceIntent(), 0, START_ID)

        assertEquals(Service.START_NOT_STICKY, result)
        assertEquals(START_ID, shadowService.stopSelfId)
        assertFalse(nodeServiceFgState.isForegroundServiceRunning)
    }

    @Test
    fun `stop action stops the service and clears its flag`() = test {
        val service = startService()
        testScheduler.advanceUntilIdle()
        val shadowService = Shadows.shadowOf(service)
        assertTrue(nodeServiceFgState.isForegroundServiceRunning)

        val result = service.onStartCommand(
            serviceIntent(LightningNodeService.ACTION_STOP_SERVICE_AND_APP),
            0,
            STOP_START_ID,
        )

        assertEquals(Service.START_NOT_STICKY, result)
        assertTrue(shadowService.isStoppedBySelf)
        assertTrue(shadowService.isForegroundStopped)
        assertEquals(STOP_START_ID, shadowService.stopSelfId)
        assertFalse(nodeServiceFgState.isForegroundServiceRunning)
    }

    @Test
    @Config(sdk = [35])
    fun `foreground service timeout stops the service and clears its flag`() = test {
        val service = startService()
        testScheduler.advanceUntilIdle()
        val shadowService = Shadows.shadowOf(service)

        service.onTimeout(TIMEOUT_START_ID, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

        assertTrue(shadowService.isStoppedBySelf)
        assertTrue(shadowService.isForegroundStopped)
        assertEquals(TIMEOUT_START_ID, shadowService.stopSelfId)
        assertFalse(nodeServiceFgState.isForegroundServiceRunning)
    }

    @Test
    fun `stop service action schedules widget catch-up before shutdown`() = test {
        val service = createService()

        service.onStartCommand(
            serviceIntent(LightningNodeService.ACTION_STOP_SERVICE_AND_APP),
            0,
            STOP_START_ID,
        )
        testScheduler.advanceUntilIdle()

        inOrder(appWidgetRefreshScheduler) {
            verify(appWidgetRefreshScheduler).ensureScheduled(AppWidgetRefreshReason.SERVICE_STOP_ACTION)
            verify(appWidgetRefreshScheduler).requestCatchUp(AppWidgetRefreshReason.SERVICE_STOP_ACTION)
        }
    }

    private fun createService(): LightningNodeService {
        return Robolectric.buildService(LightningNodeService::class.java)
            .create()
            .get()
    }

    private fun startService(): LightningNodeService {
        val service = createService()
        service.onStartCommand(serviceIntent(), 0, START_ID)
        return service
    }

    private fun serviceIntent(action: String = LightningNodeService.ACTION_START_SERVICE): Intent {
        return Intent(context, LightningNodeService::class.java).apply {
            this.action = action
        }
    }
}
