package to.bitkit.wear.ui.components

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * When a success is first shown and celebrated: once, as it is first shown awake, and never again on waking, on being
 * shown again or on a new screen.
 */
@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class CelebrationTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private var key by mutableStateOf<String?>("payment-0")
    private var isAmbient by mutableStateOf(false)
    private var celebration: Celebration? = null

    private fun setContent() = composeRule.setContent { celebration = rememberCelebration(key, isAmbient) }

    private fun isCelebrated(): Boolean {
        composeRule.waitForIdle()
        return checkNotNull(celebration).isCelebrated
    }

    @Test
    fun `a success first shown awake is celebrated until the watch goes ambient, and not again on waking`() {
        setContent()
        assertTrue(isCelebrated())

        isAmbient = true
        assertFalse(isCelebrated())

        isAmbient = false
        assertFalse(isCelebrated())
    }

    @Test
    fun `a success first shown in ambient mode is never celebrated`() {
        isAmbient = true
        setContent()
        assertFalse(isCelebrated())

        isAmbient = false
        assertFalse(isCelebrated())
    }

    @Test
    fun `no success is no celebration, and the next success is celebrated`() {
        key = null
        setContent()
        assertFalse(isCelebrated())

        key = "payment-0"
        assertTrue(isCelebrated())
        key = null
        assertFalse(isCelebrated())
        key = "payment-1"
        assertTrue(isCelebrated())
    }

    @Test
    fun `a success cut short awake and shown again is not celebrated again`() {
        setContent()
        assertTrue(isCelebrated())

        key = null
        assertFalse(isCelebrated())
        key = "payment-0"
        assertFalse(isCelebrated())
        assertFalse(checkNotNull(celebration).isFirstShown)
    }

    @Test
    fun `a success is first shown once, in ambient mode too`() {
        isAmbient = true
        var firstShows = 0
        composeRule.setContent { if (rememberCelebration(key, isAmbient).isFirstShown) firstShows++ }
        composeRule.waitForIdle()
        assertEquals(1, firstShows)

        isAmbient = false
        composeRule.waitForIdle()
        assertEquals(1, firstShows)
    }

    @Test
    fun `a success is neither celebrated nor first shown again when the screen is made again`() {
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent { celebration = rememberCelebration(key, isAmbient) }
        assertTrue(isCelebrated())

        restoration.emulateSavedInstanceStateRestore()

        assertEquals(Celebration(isFirstShown = false, isCelebrated = false), celebration)
    }
}
