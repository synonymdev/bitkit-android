package to.bitkit.ui.screens.wipe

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
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.test.assertEquals

@ComposeUi
class WipeGateScreenTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun pendingChannelMigrationAddsWarningAndCancelKeepsWallet() = checkReset(pending = true)

    @Test
    fun resetWithoutPendingMigrationShowsOnlyTheStandardDescription() = checkReset(pending = false)

    private fun checkReset(pending: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val description = context.getString(R.string.security__reset_dialog_desc)
        val warning = context.getString(R.string.security__reset_dialog_channel_migration)
        val channelCheck = CompletableDeferred<Boolean>()
        var resets = 0
        composeTestRule.setContent {
            AppThemeSurface {
                WipeGateContent(
                    uiState = WipeGateUiState(mode = WipeGateMode.BLOCKED),
                    isChannelMigrationPending = { channelCheck.await() },
                    onClickRetry = {},
                    onClickExportLogs = {},
                    onConfirmReset = { resets++ },
                )
            }
        }

        composeTestRule.onNodeWithTag("WipeGateReset").performClick()
        composeTestRule.onNodeWithTag("DialogConfirm").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("DialogCancel").assertIsEnabled()
        channelCheck.complete(pending)
        composeTestRule.onNodeWithTag("DialogConfirm").assertIsEnabled()
        composeTestRule.onNodeWithText(if (pending) "$description\n\n$warning" else description).assertExists()
        composeTestRule.onNodeWithTag(if (pending) "DialogCancel" else "DialogConfirm").performClick()
        composeTestRule.onNodeWithTag("DialogConfirm").assertDoesNotExist()
        composeTestRule.runOnIdle { assertEquals(if (pending) 0 else 1, resets) }
    }
}
