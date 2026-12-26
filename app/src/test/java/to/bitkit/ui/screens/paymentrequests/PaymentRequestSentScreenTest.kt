package to.bitkit.ui.screens.paymentrequests

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.models.PubkyProfile
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.ui.theme.AppThemeSurface

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class PaymentRequestSentScreenTest {
    private companion object {
        const val PAYER = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
    }

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `a queued request doesn't read sent, and reads failed once its delivery fails while the screen is open`() {
        var sent by mutableStateOf(
            PaykitSentRequest("sent", PAYER, 25_000uL, "", createdAtMs = 0, status = PaykitSentRequest.Status.SENDING)
        )
        composeRule.setContent {
            AppThemeSurface {
                PaymentRequestSentContent(sent = sent, contact = PubkyProfile.placeholder(PAYER), onDone = {})
            }
        }
        composeRule.onNodeWithText("Queued").assertExists()
        composeRule.onNodeWithText("Sent").assertDoesNotExist()
        composeRule.onNodeWithTag("PaymentRequestSentCheck").assertExists()

        composeRule.runOnIdle { sent = sent.copy(status = PaykitSentRequest.Status.FAILED) }

        composeRule.onNodeWithText("FAILED TO SEND").assertExists()
        composeRule.onNodeWithText("Failed To Send").assertExists()
        composeRule.onNodeWithText("Unavailable").assertDoesNotExist()
        composeRule.onNodeWithText("Queued").assertDoesNotExist()
        composeRule.onNodeWithText("Sent").assertDoesNotExist()
        composeRule.onNodeWithTag("PaymentRequestSentCheck").assertDoesNotExist()
        composeRule.onNodeWithText("Payment Requested", ignoreCase = true).assertDoesNotExist()
        composeRule.onNodeWithText("You have sent a payment request").assertDoesNotExist()
    }
}
