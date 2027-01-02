package to.bitkit.ui.screens.wallets.send

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.models.TransactionSpeed
import to.bitkit.ui.theme.AppThemeSurface

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class SendFeeCustomScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `continue waits for the check of the rate while its total stays`() {
        val state = MutableStateFlow(
            SendFeeUiState(
                custom = TransactionSpeed.Custom(9u),
                input = "9",
                totalFeeText = "1269 for this transaction",
                isCheckingCustom = true,
            )
        )
        val viewModel = mock<SendFeeViewModel> { on { uiState } doReturn state }
        composeRule.setContent {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                AppThemeSurface {
                    SendFeeCustomScreen(onBack = {}, onContinue = {}, viewModel = viewModel)
                }
            }
        }
        composeRule.onNodeWithTag("continue_btn").assertIsNotEnabled()
        composeRule.onNodeWithText("1269 for this transaction").assertExists()

        state.update { it.copy(isCheckingCustom = false) }

        composeRule.onNodeWithTag("continue_btn").assertIsEnabled()
    }
}
