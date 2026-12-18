package to.bitkit.ui.sheets

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import org.junit.Rule
import org.junit.Test
import to.bitkit.R
import to.bitkit.test.annotations.ComposeUi
import to.bitkit.ui.LocalBottomSheetOverlayState
import to.bitkit.ui.components.BottomSheetOverlayHost
import to.bitkit.ui.components.BottomSheetOverlayState
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.test.assertEquals

@ComposeUi
@OptIn(ExperimentalMaterial3Api::class)
class ForgotPinSheetTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun pendingChannelsShowWarningAndBackDoesNotReset() = checkSheet(pending = true)

    @Test
    fun noPendingChannelsShowStandardCopyAndResetOnce() = checkSheet(pending = false)

    private fun checkSheet(pending: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val description = context.getString(R.string.security__pin_forgot_text)
        val warning = context.getString(R.string.security__reset_dialog_channel_migration)
        val reset = context.getString(R.string.security__pin_forgot_reset)
        val overlay = BottomSheetOverlayState()
        val visible = mutableStateOf(true)
        val channelCheck = CompletableDeferred<Boolean>()
        var resets = 0
        compose.setContent {
            AppThemeSurface {
                CompositionLocalProvider(LocalBottomSheetOverlayState provides overlay) {
                    if (visible.value) {
                        ForgotPinSheet(
                            isChannelMigrationPending = { channelCheck.await() },
                            onDismiss = { visible.value = false },
                            onResetClick = { resets++ },
                        )
                    }
                    BottomSheetOverlayHost(state = overlay)
                }
            }
        }

        compose.onNodeWithText(reset).assertIsNotEnabled()
        channelCheck.complete(pending)
        compose.onNodeWithText(reset).assertIsEnabled()
        compose.onNodeWithText(if (pending) "$description\n\n$warning" else description).assertIsDisplayed()
        compose.onNodeWithText(reset).assertIsDisplayed()
        if (pending) {
            compose.onNodeWithTag("NavigationBack").performClick()
        } else {
            compose.onNodeWithText(reset).performClick()
        }
        compose.onNodeWithTag("ForgotPIN").assertDoesNotExist()
        compose.runOnIdle { assertEquals(if (pending) 0 else 1, resets) }
    }
}
