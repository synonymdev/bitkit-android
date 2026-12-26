package to.bitkit.ui.components

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.ui.theme.AppThemeSurface

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class SparkBalanceBarTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `an empty balance that receives shows zero and no limit`() {
        composeRule.setContent {
            AppThemeSurface { SparkBalanceBar(balanceSats = 0L, isReceiving = true) }
        }

        composeRule.onNodeWithText("0", substring = true).assertExists()
        composeRule.onNodeWithText("no limit").assertExists()
    }
}
