package to.bitkit.repositories

import android.app.Activity
import android.util.Log
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.atLeast
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import to.bitkit.App
import to.bitkit.CurrentActivity
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.env.Env
import to.bitkit.services.CurrencyService
import to.bitkit.services.NodeServiceFgState
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.time.Clock

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CurrencyRepoBackgroundTest : BaseUnitTest() {
    private val currencyService = mock<CurrencyService>()
    private val settingsStore = mock<SettingsStore> { on { data }.thenReturn(flowOf(SettingsData())) }
    private val cacheStore = mock<CacheStore> { on { data }.thenReturn(flowOf(AppCacheData())) }
    private val nodeServiceFgState = NodeServiceFgState()
    private val currentActivity = CurrentActivity()

    private val pollScheduler = TestCoroutineScheduler()

    @Before
    fun setUp() {
        App.currentActivity = currentActivity
        whenever { currencyService.fetchLatestRates() }.thenAnswer { throw AppError("Unable to resolve host") }
        ShadowLog.clear()
    }

    @After
    fun tearDown() {
        App.currentActivity = null
    }

    @Test
    fun `rates keep polling with no started activity`() = test {
        createSut()

        pollScheduler.advanceTimeBy(Env.fxRateRefreshInterval + 1_000)

        verifyBlocking(currencyService, atLeast(2)) { fetchLatestRates() }
    }

    @Test
    fun `a failed refresh in the background logs at debug`() = test {
        createSut()

        assertEquals(setOf(Log.DEBUG), refreshFailureLevels())
    }

    @Test
    fun `a failed refresh on screen logs an error`() = test {
        currentActivity.onActivityStarted(mock<Activity>())

        createSut()

        assertEquals(setOf(Log.ERROR), refreshFailureLevels())
    }

    @Test
    fun `a failed refresh in the background logs an error while the foreground service runs`() = test {
        nodeServiceFgState.setForegroundServiceRunning(true)

        createSut()

        assertEquals(setOf(Log.ERROR), refreshFailureLevels())
    }

    private fun refreshFailureLevels(): Set<Int> {
        pollScheduler.runCurrent()
        return ShadowLog.getLogsForTag("APP")
            .filter { "Currency rates refresh failed" in it.msg }
            .map { it.type }
            .toSet()
    }

    private fun createSut() = CurrencyRepo(
        bgDispatcher = StandardTestDispatcher(pollScheduler),
        currencyService = currencyService,
        settingsStore = settingsStore,
        cacheStore = cacheStore,
        clock = Clock.System,
        nodeServiceFgState = nodeServiceFgState,
        enablePolling = true,
    )
}
