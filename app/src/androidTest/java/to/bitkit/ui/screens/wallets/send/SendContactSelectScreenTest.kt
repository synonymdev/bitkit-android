package to.bitkit.ui.screens.wallets.send

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import kotlinx.collections.immutable.persistentListOf
import org.junit.Rule
import org.junit.Test
import to.bitkit.models.PubkyProfile
import to.bitkit.test.annotations.ComposeUi
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.test.assertEquals

@ComposeUi
class SendContactSelectScreenTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun tappingAContactPaysThatContact() {
        var selected: String? = null
        composeTestRule.setContent {
            AppThemeSurface {
                CompositionLocalProvider(LocalInspectionMode provides true) {
                    SendContactSelectContent(
                        uiState = SendContactSelectUiState(
                            contacts = persistentListOf(
                                PubkyProfile.placeholder("alice"),
                                PubkyProfile.placeholder("bob"),
                            ),
                            isIdentityChecked = true,
                        ),
                        onContactClick = { selected = it },
                    )
                }
            }
        }
        composeTestRule.onNodeWithTag("SendContactSelectScreen").assertIsDisplayed()
        composeTestRule.onNodeWithTag("SendContact_bob").performClick()
        composeTestRule.runOnIdle { assertEquals("bob", selected) }
    }
}
