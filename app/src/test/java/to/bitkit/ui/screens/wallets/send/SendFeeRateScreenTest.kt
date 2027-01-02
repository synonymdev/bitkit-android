package to.bitkit.ui.screens.wallets.send

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.models.FeeRate
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.SendUiState

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class SendFeeRateScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `continue waits for the check of a tapped fee`() {
        val state = MutableStateFlow(
            SendFeeUiState(
                fees = persistentMapOf(FeeRate.FAST to 0L, FeeRate.NORMAL to 400L),
                selected = FeeRate.NORMAL,
                waitingRate = FeeRate.FAST,
            )
        )
        val viewModel = mock<SendFeeViewModel> { on { uiState } doReturn state }
        composeRule.setContent {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                AppThemeSurface {
                    SendFeeRateScreen(
                        sendUiState = SendUiState(),
                        viewModel = viewModel,
                        onBack = {},
                        onContinue = {},
                        onSelect = {},
                        onSelectInstant = {},
                    )
                }
            }
        }
        composeRule.onNodeWithTag("continue_btn").assertIsNotEnabled()

        state.update { it.copy(waitingRate = null) }

        composeRule.onNodeWithTag("continue_btn").assertIsEnabled()
    }
}
