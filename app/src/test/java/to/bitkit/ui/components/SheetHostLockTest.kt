package to.bitkit.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@OptIn(ExperimentalMaterial3Api::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class SheetHostLockTest {
    @get:Rule
    val composeRule = createComposeRule()

    private var isOpen by mutableStateOf(true)
    private var isLocked by mutableStateOf(false)
    private var dismissCount = 0
    private val closingChanges = mutableListOf<Boolean>()

    @Before
    fun setUp() {
        composeRule.setContent {
            AppThemeSurface {
                SheetHost(
                    shouldExpand = isOpen,
                    onDismiss = {
                        dismissCount++
                        isOpen = false
                    },
                    dismissEnabled = !isLocked,
                    onClosingChange = { closingChanges += it },
                    sheets = { Box(Modifier.fillMaxWidth().height(320.dp).testTag("Sheet")) },
                    content = { Box(Modifier.fillMaxSize()) },
                )
            }
        }
        composeRule.waitForIdle()
    }

    @Test
    fun `a sheet that is locked while it closes still closes`() {
        val openTop = sheetTop()
        composeRule.mainClock.autoAdvance = false
        clickScrim()
        composeRule.mainClock.advanceTimeUntil { sheetTop() > openTop }
        assertEquals(0, dismissCount)
        assertEquals(listOf(true), closingChanges, "Told before the sheet is off screen")

        composeRule.runOnUiThread { isLocked = true }
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()

        assertEquals(1, dismissCount)
        assertEquals(listOf(true), closingChanges)
    }

    @Test
    fun `a locked sheet stays, also when one before it closed`() {
        swipeSheetDown()
        composeRule.waitForIdle()
        assertEquals(1, dismissCount)

        composeRule.runOnUiThread { isOpen = true }
        composeRule.waitForIdle()
        composeRule.runOnUiThread { isLocked = true }
        composeRule.waitForIdle()
        assertEquals(listOf(true, false), closingChanges)
        swipeSheetDown()
        composeRule.waitForIdle()

        assertEquals(1, dismissCount)
        assertEquals(listOf(true, false), closingChanges)
        composeRule.onNodeWithTag("Sheet").assertIsDisplayed()
    }

    private fun sheetTop() = composeRule.onNodeWithTag("Sheet").getUnclippedBoundsInRoot().top

    // The scrim takes no tap while the sheet is locked, but the sheet can still be dragged
    private fun swipeSheetDown() {
        composeRule.onNodeWithTag("Sheet").performTouchInput { swipeDown() }
    }

    private fun clickScrim() {
        // Past the click debounce, which reads the system clock
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        composeRule.onRoot().performTouchInput { click(Offset(center.x, 50f)) }
    }
}
