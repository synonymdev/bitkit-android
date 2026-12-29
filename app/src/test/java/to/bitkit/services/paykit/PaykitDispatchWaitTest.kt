package to.bitkit.services.paykit

import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals

class PaykitDispatchWaitTest {
    @Test
    fun `a count cancelled while it asks whether something is paid stops nothing more`() = runTest {
        var asked = 0
        var stops = 0
        lateinit var count: Job
        count = launch {
            stopDispatchWaits(
                isPaying = {
                    // The first stop comes with the fifth second.
                    if (++asked == 6) count.cancel()
                    false
                },
            ) { stops++ }
        }
        count.join()

        assertEquals(6, asked)
        assertEquals(1, stops)
    }

    @Test
    fun `a screen left while the count asks whether something is paid stops nothing more`() = runTest {
        var asked = 0
        var stops = 0
        stopDispatchWaits(
            isShown = { asked < 6 },
            isPaying = {
                asked++
                false
            },
        ) { stops++ }

        assertEquals(6, asked)
        assertEquals(1, stops)
    }
}
