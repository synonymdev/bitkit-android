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
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.models.PubkyProfile
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class ContactsScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `the retry shows below the contacts only while ring has to approve bitkit, and in no search`() {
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
        // Buttons drop clicks closer together than their debounce, which a fresh test clock always is.
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        composeRule.onNodeWithTag("ContactsRetry").performClick()
        assertEquals(1, retries)

        for (found in listOf(uiState.contacts, persistentListOf<PubkyProfile>())) {
            uiState = uiState.copy(contacts = found, searchText = "Al")
            composeRule.onNodeWithTag("ContactsRetry").assertDoesNotExist()
        }
    }
}
