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

/** When a success is celebrated: once, as it is first shown awake, and never again on waking or a new screen. */
@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class CelebrationTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private var key by mutableStateOf<String?>("payment-0")
    private var isAmbient by mutableStateOf(false)
    private var isCelebrated: Boolean? = null

    private fun setContent() = composeRule.setContent { isCelebrated = rememberCelebration(key, isAmbient) }

    private fun isCelebrated(): Boolean {
        composeRule.waitForIdle()
        return checkNotNull(isCelebrated)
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
    fun `a success is not celebrated again when the screen is made again`() {
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent { isCelebrated = rememberCelebration(key, isAmbient) }
        assertTrue(isCelebrated())

        restoration.emulateSavedInstanceStateRestore()

        assertEquals(false, isCelebrated)
    }
}
