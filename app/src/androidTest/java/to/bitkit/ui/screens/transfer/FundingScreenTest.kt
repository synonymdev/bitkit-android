package to.bitkit.ui.screens.transfer

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import to.bitkit.test.annotations.ComposeUi
import to.bitkit.ui.theme.AppThemeSurface

/** Without a usable Spark no funding option responds, and Learn More is offered. */
@HiltAndroidTest
@ComposeUi
class FundingScreenTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @get:Rule
    val hiltRule = HiltAndroidRule(this)

    @Before
    fun setup() {
        hiltRule.inject()
        composeTestRule.setContent {
            AppThemeSurface { FundingScreen(canFundWithSpark = false) }
        }
    }

    @Test
    fun everyOptionIsDisabledWithoutSpark() {
        composeTestRule.onNodeWithTag("FundTransfer").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("FundHardware").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("FundReceive").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("FundLearnMore").assertExists()
    }
}
