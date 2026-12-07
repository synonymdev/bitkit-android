package to.bitkit.wear.data

import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class ActivityScreenMonitorTest {
    private val sut = ActivityScreenMonitor(ApplicationProvider.getApplicationContext())

    @Test
    fun `the activity's pause counts at once, and a quick return still counts it`() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        assertTrue(sut.isResumed.value)
        assertEquals(0L, sut.pauses.value)

        activity.pause()

        assertFalse(sut.isResumed.value)
        assertEquals(1L, sut.pauses.value)

        activity.resume()

        assertTrue(sut.isResumed.value)
        assertEquals(1L, sut.pauses.value)
    }
}
