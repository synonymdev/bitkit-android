package to.bitkit.ui.screens.wallets.receive

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onChild
import androidx.compose.ui.test.onNodeWithTag
import kotlinx.collections.immutable.persistentListOf
import org.junit.Rule
import org.junit.Test
import to.bitkit.repositories.AmountInputHandler
import to.bitkit.test.annotations.ComposeUi
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.AmountInputViewModel

@ComposeUi
class EditInvoiceScreenTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun paymentRequestActionAndShowQrAreVisibleWhenEligible() {
        val amountInputViewModel = AmountInputViewModel(AmountInputHandler.stub())
        composeTestRule.setContent {
            AppThemeSurface {
                EditInvoiceContent(
                    amountInputViewModel = amountInputViewModel,
                    noteText = "Dinner",
                    keyboardVisible = false,
                    tags = persistentListOf(),
                    onBack = {},
                    onContinueKeyboard = {},
                    onClickBalance = {},
                    onContinueGeneral = {},
                    onClickAddTag = {},
                    onTextChanged = {},
                    onClickTag = {},
                    showPaymentRequestButton = true,
                )
            }
        }

        composeTestRule.onNodeWithTag("PaymentRequestSendButton").assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestSendButton").onChild().assertIsNotEnabled()
        composeTestRule.onNodeWithTag("ShowQrReceive").assertIsDisplayed()
    }

    @Test
    fun paymentRequestActionIsHiddenWithoutEligibleContact() {
        val amountInputViewModel = AmountInputViewModel(AmountInputHandler.stub())
        composeTestRule.setContent {
            AppThemeSurface {
                EditInvoiceContent(
                    amountInputViewModel = amountInputViewModel,
                    noteText = "",
                    keyboardVisible = false,
                    tags = persistentListOf(),
                    onBack = {},
                    onContinueKeyboard = {},
                    onClickBalance = {},
                    onContinueGeneral = {},
                    onClickAddTag = {},
                    onTextChanged = {},
                    onClickTag = {},
                )
            }
        }

        composeTestRule.onNodeWithTag("PaymentRequestSendButton").assertDoesNotExist()
        composeTestRule.onNodeWithTag("ShowQrReceive").assertIsDisplayed()
    }
}
