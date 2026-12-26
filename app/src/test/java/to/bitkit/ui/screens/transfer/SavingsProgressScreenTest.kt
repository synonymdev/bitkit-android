package to.bitkit.ui.screens.transfer

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.width
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.models.SavingsProgressState
import to.bitkit.ui.LocalDrawerState
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.AppViewModel
import to.bitkit.viewmodels.TransferViewModel
import kotlin.test.assertEquals
import kotlin.test.assertNull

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
    fun `back and the menu lead out while the transfer runs`() {
        var backs = 0
        lateinit var dispatcher: OnBackPressedDispatcher
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            dispatcher = requireNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            BackHandler { backs++ }
            CompositionLocalProvider(LocalDrawerState provides rememberDrawerState(DrawerValue.Closed)) {
                AppThemeSurface { SavingsProgressContent(progressState = SavingsProgressState.PROGRESS) }
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        composeRule.runOnUiThread { dispatcher.onBackPressed() }

        assertEquals(1, backs)
        composeRule.onNodeWithTag("HeaderMenu").assertExists()
    }

    @Test
    fun `a result is shown once and handed back`() {
        val progress = MutableStateFlow<SavingsProgressState?>(SavingsProgressState.INTERRUPTED)
        val app = mock<AppViewModel>()
        var exits = 0
        val transfer = mock<TransferViewModel> {
            on { savingsProgress } doReturn progress
            on { isSparkWithdrawFailed } doReturn MutableStateFlow(true)
            on { onSavingsResultShown() } doAnswer { progress.value = null }
        }
        composeRule.setContent {
            AppThemeSurface {
                SavingsProgressScreen(app, transfer, mock(), onContinueClick = { exits++ })
            }
        }
        composeRule.waitForIdle()

        verify(transfer, times(1)).onSavingsResultShown()
        composeRule.onNodeWithTag("TransferSuccess").assertExists()
        assertNull(progress.value)
        assertEquals(0, exits, "the result closed by itself")
    }

    @Test
    fun `progress with no transfer to show leaves`() {
        var exits = 0
        val transfer = mock<TransferViewModel> {
            on { savingsProgress } doReturn MutableStateFlow(null)
        }
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            AppThemeSurface {
                SavingsProgressScreen(mock(), transfer, mock(), onContinueClick = { exits++ })
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        assertEquals(1, exits)
    }

    private fun setContent(state: SavingsProgressState) {
        composeRule.setContent { AppThemeSurface { SavingsProgressContent(progressState = state) } }
    }
}
