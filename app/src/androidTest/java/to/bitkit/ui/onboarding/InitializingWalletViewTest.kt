package to.bitkit.ui.onboarding

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Rule
import org.junit.Test
import to.bitkit.test.annotations.ComposeUi
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.RestoreState
import kotlin.test.assertEquals

@ComposeUi
class InitializingWalletViewTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun slowRestoreCompletesOnlyAfterItIsAnswered() {
        var restore: RestoreState by mutableStateOf(RestoreState.InProgress.Metadata)
        var completionCount = 0
        composeTestRule.mainClock.autoAdvance = false
        composeTestRule.setContent {
            AppThemeSurface {
                InitializingWalletView(
                    shouldFinish = restore.isAnswered(),
                    onComplete = { completionCount++ },
                )
            }
        }

        composeTestRule.mainClock.advanceTimeBy(LOADING_MS.toLong() + 1000)
        composeTestRule.runOnIdle { assertEquals(0, completionCount) }

        composeTestRule.runOnIdle { restore = RestoreState.Completed() }
        composeTestRule.mainClock.advanceTimeBy(1000)
        composeTestRule.runOnIdle { assertEquals(1, completionCount) }
    }
}
