package to.bitkit.ui.settings.general

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import kotlinx.collections.immutable.persistentListOf
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.R
import to.bitkit.ui.screens.wallets.HwWalletDetailUiState
import to.bitkit.ui.theme.AppThemeSurface

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class HardwareWalletsSettingsScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Config(sdk = [34], qualifiers = "w300dp-h375dp-port")
    @Test
    fun `short window scrolls to the heading and body above the add button`() {
        composeRule.setContent {
            AppThemeSurface {
                Content(wallets = persistentListOf(), uiState = HwWalletDetailUiState())
            }
        }
        val body = ApplicationProvider.getApplicationContext<android.content.Context>()
            .getString(R.string.hardware__intro_text)

        composeRule.onNodeWithText("Add your", substring = true, ignoreCase = true)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(body).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("AddHardwareWallet").assertIsDisplayed()
    }
}
