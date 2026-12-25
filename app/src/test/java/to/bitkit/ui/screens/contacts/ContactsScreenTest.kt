package to.bitkit.ui.screens.contacts

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.collections.immutable.persistentListOf
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.models.PubkyProfile
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.test.assertEquals

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class ContactsScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `the retry shows below the contacts only while ring has to approve bitkit`() {
        var uiState by mutableStateOf(
            ContactsUiState(
                contacts = persistentListOf(PubkyProfile.placeholder("pubkyalice").copy(name = "Alice")),
                isIdentityChecked = true,
                canImportFromPubky = true,
                canRetryWallet = true,
            ),
        )
        var retries = 0
        composeRule.setContent {
            AppThemeSurface {
                ContactsContent(
                    uiState = uiState,
                    onBackClick = {},
                    onClickMyProfile = {},
                    onClickContact = {},
                    onSearchTextChange = {},
                    onAddContact = {},
                    onScanQr = {},
                    onImportFromPubky = {},
                    onRetryWallet = { retries++ },
                    openAddContactSheet = false,
                )
            }
        }
        composeRule.onNodeWithText("Alice").assertIsDisplayed()
        composeRule.onNodeWithTag("ContactsRetry").assertDoesNotExist()

        uiState = uiState.copy(needsApproval = true)

        composeRule.onNodeWithText("Alice").assertIsDisplayed()
        composeRule.onNodeWithTag("ContactsRetry").performClick()
        assertEquals(1, retries)
    }
}
