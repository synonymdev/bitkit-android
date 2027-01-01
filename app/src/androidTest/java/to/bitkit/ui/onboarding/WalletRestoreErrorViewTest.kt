package to.bitkit.ui.onboarding

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import to.bitkit.R
import to.bitkit.test.annotations.ComposeUi
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.RestoreState
import kotlin.test.assertEquals

@ComposeUi
class WalletRestoreErrorViewTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun failedRestoreCanBeDismissedOnlyAfterRepeatedFailuresAndConfirmation() {
        var restore by mutableStateOf<RestoreState>(RestoreState.BackupFailed(0, hasPendingWalletRestore = false))
        var dismissed = 0
        composeTestRule.setContent {
            AppThemeSurface {
                CompositionLocalProvider(LocalInspectionMode provides true) {
                    val failed = restore as? RestoreState.BackupFailed
                    if (failed != null) {
                        WalletRestoreErrorView(
                            retryCount = failed.retryCount(),
                            allowProceedWithoutRestore = !failed.hasPendingWalletRestore,
                            onRetry = {},
                            onProceedWithoutRestore = {
                                restore = RestoreState.Settled
                                dismissed++
                            },
                        )
                    }
                }
            }
        }
        composeTestRule.onNodeWithTag("ProceedWithoutBackupButton").assertDoesNotExist()
        composeTestRule.runOnIdle { restore = RestoreState.BackupFailed(1, hasPendingWalletRestore = false) }
        composeTestRule.onNodeWithTag("ProceedWithoutBackupButton").assertDoesNotExist()
        composeTestRule.runOnIdle { restore = RestoreState.BackupFailed(2, hasPendingWalletRestore = false) }
        composeTestRule.onNodeWithTag("ProceedWithoutBackupButton").assertIsDisplayed().performClick()
        val confirm = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.common__yes_proceed)
        composeTestRule.onNodeWithText(confirm).performClick()
        composeTestRule.onNodeWithTag("ProceedWithoutBackupButton").assertDoesNotExist()
        composeTestRule.onNodeWithTag("TryAgainButton").assertDoesNotExist()
        composeTestRule.runOnIdle { assertEquals(1, dismissed) }
    }

    @Test
    fun pendingRecoveryOnlyOffersRetryAfterRepeatedFailures() {
        var retries = 0
        composeTestRule.setContent {
            AppThemeSurface {
                CompositionLocalProvider(LocalInspectionMode provides true) {
                    WalletRestoreErrorView(
                        retryCount = 3,
                        allowProceedWithoutRestore = false,
                        onRetry = { retries++ },
                        onProceedWithoutRestore = { error("Pending recovery must not be dismissed") },
                    )
                }
            }
        }
        composeTestRule.onNodeWithTag("ProceedWithoutBackupButton").assertDoesNotExist()
        composeTestRule.onNodeWithTag("TryAgainButton").assertIsDisplayed().performClick()
        composeTestRule.runOnIdle { assertEquals(1, retries) }
    }

    @Test
    fun pendingRecoveryRemovesAnAlreadyOpenProceedDialog() {
        var allowed by mutableStateOf(true)
        composeTestRule.setContent {
            AppThemeSurface {
                CompositionLocalProvider(LocalInspectionMode provides true) {
                    WalletRestoreErrorView(
                        retryCount = 3,
                        allowProceedWithoutRestore = allowed,
                        onRetry = {},
                        onProceedWithoutRestore = { error("Pending recovery must not be dismissed") },
                    )
                }
            }
        }
        composeTestRule.onNodeWithTag("ProceedWithoutBackupButton").performClick()
        composeTestRule.onNodeWithTag("ProceedWithoutBackupDialog").assertIsDisplayed()
        composeTestRule.runOnIdle { allowed = false }
        composeTestRule.onNodeWithTag("ProceedWithoutBackupDialog").assertDoesNotExist()
        composeTestRule.onNodeWithTag("ProceedWithoutBackupButton").assertDoesNotExist()
    }
}
