package to.bitkit.ui.screens.transfer

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.width
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.ui.LocalDrawerState
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.test.assertEquals

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class SavingsProgressScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `a spark failure shows the failed state with an ok button`() {
        setContent(SavingsProgressState.SPARK_FAILED)

        composeRule.onNodeWithTag("SavingsSparkFailed").assertExists()
        composeRule.onNodeWithText("failed", substring = true, ignoreCase = true).assertExists()
        composeRule.onNodeWithText("powered by Spark couldn't move to savings", substring = true).assertExists()
        composeRule.onNodeWithTag("SavingsSparkFailed-button").assertExists()
    }

    @Test
    fun `a spark failure while channels move says the channel funds still move`() {
        setContent(SavingsProgressState.SPARK_FAILED_PARTIAL)

        composeRule.onNodeWithText("Your channel funds are moving to savings", substring = true).assertExists()
        composeRule.onNodeWithTag("SavingsSparkFailed-button").assertExists()
    }

    @Config(sdk = [34], qualifiers = "w448dp-h997dp")
    @Test
    fun `the rings take the share of the screen width ios gives them`() {
        setContent(SavingsProgressState.PROGRESS)

        val rings = composeRule.onNodeWithTag("TransferAnimation").getUnclippedBoundsInRoot()

        assertEquals(448f * 311f / 402f, rings.width.value, 0.5f)
    }

    @Test
    fun `back and the menu leave the screen only after the transfer ended`() {
        val state = mutableStateOf(SavingsProgressState.PROGRESS)
        var backs = 0
        lateinit var dispatcher: OnBackPressedDispatcher
        composeRule.setContent {
            dispatcher = requireNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            BackHandler { backs++ }
            CompositionLocalProvider(LocalDrawerState provides rememberDrawerState(DrawerValue.Closed)) {
                AppThemeSurface { SavingsProgressContent(progressState = state.value) }
            }
        }
        composeRule.mainClock.autoAdvance = false

        composeRule.runOnUiThread { dispatcher.onBackPressed() }
        assertEquals(0, backs, "back left the progress screen while the transfer ran")
        composeRule.onNodeWithTag("HeaderMenu").assertDoesNotExist()

        state.value = SavingsProgressState.SUCCESS
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        composeRule.runOnUiThread { dispatcher.onBackPressed() }
        assertEquals(1, backs)
        composeRule.onNodeWithTag("HeaderMenu").assertExists()
    }

    private fun setContent(state: SavingsProgressState) {
        composeRule.setContent { AppThemeSurface { SavingsProgressContent(progressState = state) } }
    }
}
