package to.bitkit.services

import android.app.Activity
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.mock
import to.bitkit.App
import to.bitkit.CurrentActivity
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NodeServiceFgStateTest {
    private val sut = NodeServiceFgState()
    private val activity = mock<Activity>()
    private val currentActivity = CurrentActivity()

    @Before
    fun setUp() {
        App.currentActivity = currentActivity
    }

    @After
    fun tearDown() {
        App.currentActivity = null
    }

    @Test
    fun `network is not restricted while an activity is started`() {
        currentActivity.onActivityStarted(activity)

        assertFalse(sut.isNetworkRestricted)
    }

    @Test
    fun `network is restricted once the last activity stops`() {
        currentActivity.onActivityStarted(activity)
        currentActivity.onActivityStopped(activity)

        assertTrue(sut.isNetworkRestricted)
    }

    @Test
    fun `network is not restricted in the background while the foreground service runs`() {
        sut.setForegroundServiceRunning(true)
        assertFalse(sut.isNetworkRestricted)

        sut.setForegroundServiceRunning(false)
        assertTrue(sut.isNetworkRestricted)
    }
}
