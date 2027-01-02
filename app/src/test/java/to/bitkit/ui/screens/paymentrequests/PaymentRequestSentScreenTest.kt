package to.bitkit.ui.screens.paymentrequests

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import to.bitkit.R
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

    private val order =
        PaykitSentRequest("sent", PAYER, 25_000uL, "Lunch", createdAtMs = 0, status = PaykitSentRequest.Status.SENDING)

    @Test
    fun `a request shows the hourglass until it is delivered, and reads queued once Paykit has it`() {
        val sending = RuntimeEnvironment.getApplication().getString(R.string.wallet__payment_request_sending)
        val willSend = "Your payment request is queued and will send automatically"
        var sent by mutableStateOf(order)
        composeRule.setContent {
            AppThemeSurface {
                PaymentRequestSentContent(sent = sent, contact = PubkyProfile.placeholder(PAYER), onDone = {})
            }
        }
        for (saved in listOf(order.copy(msgId = "message"), order.copy(requestHash = "05"))) {
            composeRule.runOnIdle { sent = order }

            composeRule.onNodeWithText("Payment Request").assertExists()
            composeRule.onNodeWithText("Sending\nRequest", ignoreCase = true).assertExists()
            // The status on its card.
            composeRule.onAllNodesWithText(sending, ignoreCase = true).assertCountEquals(1)
            composeRule.onNodeWithTag("PaymentRequestSentHourglass").assertExists()
            composeRule.onNodeWithTag("PaymentRequestSentCheck").assertDoesNotExist()
            composeRule.onNodeWithText("Queued").assertDoesNotExist()
            composeRule.onNodeWithText(willSend).assertDoesNotExist()
            composeRule.onNodeWithText("Payment Requested", ignoreCase = true).assertDoesNotExist()

            composeRule.runOnIdle { sent = saved }

            composeRule.onNodeWithText("Queued").assertExists()
            composeRule.onNodeWithText(willSend).assertExists()
            composeRule.onNodeWithTag("PaymentRequestSentHourglass").assertExists()
            composeRule.onNodeWithTag("PaymentRequestSentCheck").assertDoesNotExist()

            composeRule.runOnIdle { sent = saved.copy(status = PaykitSentRequest.Status.REQUESTED) }

            composeRule.onNodeWithText("Sent").assertExists()
            composeRule.onNodeWithTag("PaymentRequestSentCheck").assertExists()
            composeRule.onNodeWithTag("PaymentRequestSentHourglass").assertDoesNotExist()
        }
    }

    @Test
    fun `a queued request doesn't read sent, and reads failed once its delivery fails while the screen is open`() {
        var sent by mutableStateOf(order.copy(msgId = "message"))
        composeRule.setContent {
            AppThemeSurface {
                PaymentRequestSentContent(sent = sent, contact = PubkyProfile.placeholder(PAYER), onDone = {})
            }
        }
        composeRule.onNodeWithText("Queued").assertExists()
        composeRule.onNodeWithText("Sent").assertDoesNotExist()
        composeRule.onNodeWithTag("PaymentRequestSentHourglass").assertExists()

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
