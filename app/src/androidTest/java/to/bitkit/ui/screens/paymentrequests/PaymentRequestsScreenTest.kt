package to.bitkit.ui.screens.paymentrequests

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.synonym.paykit.Amount
import com.synonym.paykit.RequestId
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import org.junit.Rule
import org.junit.Test
import to.bitkit.ext.toHex
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.test.annotations.ComposeUi
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.test.assertEquals

@ComposeUi
class PaymentRequestsScreenTest {
    private companion object {
        const val PUBLIC_KEY = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"

        fun incoming(hashByte: Byte, status: PaykitIncomingRequest.Status) = PaykitIncomingRequest(
            id = RequestId(ByteArray(32), ByteArray(32) { hashByte }),
            payee = PUBLIC_KEY,
            amount = Amount("btc", "0.00025"),
            note = "Dinner",
            expiresAtMs = null,
            status = status,
            manualOnly = false,
        )

        fun sent(id: String, status: PaykitSentRequest.Status) = PaykitSentRequest(
            id = id,
            payer = PUBLIC_KEY,
            sats = 10_000uL,
            note = "Lunch",
            createdAtMs = 0,
            status = status,
        )
    }

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun payableIncomingRequestOffersPayAndDismiss() {
        val request = incoming(1, PaykitIncomingRequest.Status.PAYABLE)
        val tag = request.id.requestHash.toHex()
        var paid: PaykitIncomingRequest? = null
        var declined: PaykitIncomingRequest? = null
        setContent(
            PaymentRequestsUiState(incoming = persistentListOf(request), hasLoaded = true, isIdentityChecked = true),
            onPay = { paid = it },
            onDecline = { declined = it },
        )

        composeTestRule.onNodeWithText("PAYMENT REQUESTS").assertIsDisplayed()
        composeTestRule.onNodeWithText("Waiting for payment").assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestPay-$tag").performClick()
        composeTestRule.onNodeWithTag("PaymentRequestDismiss-$tag").performClick()
        composeTestRule.runOnIdle {
            assertEquals(request, paid)
            assertEquals(request, declined)
        }
    }

    @Test
    fun activeSentRequestCanBeCancelledAndFinishedOnesMoveToEarlier() {
        var cancelled: PaykitSentRequest? = null
        val active = sent("active", PaykitSentRequest.Status.REQUESTED)
        setContent(
            PaymentRequestsUiState(
                incoming = persistentListOf(incoming(2, PaykitIncomingRequest.Status.PAID)),
                sent = persistentListOf(active, sent("done", PaykitSentRequest.Status.DECLINED)),
                hasLoaded = true,
                isIdentityChecked = true,
            ),
            onCancel = { cancelled = it },
        )

        composeTestRule.onNodeWithText("EARLIER").assertIsDisplayed()
        composeTestRule.onNodeWithText("Paid").assertIsDisplayed()
        composeTestRule.onNodeWithText("Rejected").assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestCancel-done").assertDoesNotExist()
        composeTestRule.onNodeWithTag("PaymentRequestCancel-active").performClick()
        composeTestRule.runOnIdle { assertEquals(active, cancelled) }
    }

    @Test
    fun busyRequestDisablesItsActions() {
        val request = incoming(3, PaykitIncomingRequest.Status.PAYABLE)
        val tag = request.id.requestHash.toHex()
        var paid = false
        setContent(
            PaymentRequestsUiState(
                incoming = persistentListOf(request),
                hasLoaded = true,
                isIdentityChecked = true,
                busyKeys = persistentSetOf(request.key),
            ),
            onPay = { paid = true },
        )

        composeTestRule.onNodeWithTag("PaymentRequestPay-$tag").performClick()
        composeTestRule.runOnIdle { assertEquals(false, paid) }
    }

    @Test
    fun emptyStateKeepsRequestPaymentAction() {
        var requested = false
        setContent(
            PaymentRequestsUiState(hasLoaded = true, isIdentityChecked = true),
            onRequestPayment = { requested = true },
        )

        composeTestRule.onNodeWithTag("PaymentRequestsEmptyIllustration").assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestRequestPayment").performClick()
        composeTestRule.runOnIdle { assertEquals(true, requested) }
    }

    @Test
    fun pubkyRingProfileGetsNoPayOrRequestAction() {
        val request = incoming(4, PaykitIncomingRequest.Status.PAYABLE)
        setContent(
            PaymentRequestsUiState(
                incoming = persistentListOf(request),
                hasLoaded = true,
                isUnavailable = true,
                isIdentityChecked = true,
            ),
        )

        composeTestRule.onNodeWithTag("PaymentRequestsUnavailable").assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestPay-${request.id.requestHash.toHex()}").assertDoesNotExist()
        composeTestRule.onNodeWithTag("PaymentRequestRequestPayment").assertDoesNotExist()
    }

    @Test
    fun noPayOrRequestActionBeforeTheIdentityIsChecked() {
        val request = incoming(5, PaykitIncomingRequest.Status.PAYABLE)
        setContent(PaymentRequestsUiState(incoming = persistentListOf(request), hasLoaded = true))

        composeTestRule.onNodeWithTag("PaymentRequestsLoading").assertIsDisplayed()
        composeTestRule.onNodeWithTag("PaymentRequestPay-${request.id.requestHash.toHex()}").assertDoesNotExist()
        composeTestRule.onNodeWithTag("PaymentRequestRequestPayment").assertDoesNotExist()
    }

    private fun setContent(
        uiState: PaymentRequestsUiState,
        onPay: (PaykitIncomingRequest) -> Unit = {},
        onDecline: (PaykitIncomingRequest) -> Unit = {},
        onCancel: (PaykitSentRequest) -> Unit = {},
        onRequestPayment: () -> Unit = {},
    ) {
        composeTestRule.setContent {
            AppThemeSurface {
                PaymentRequestsContent(
                    uiState = uiState,
                    contacts = persistentListOf(),
                    onBack = {},
                    onPay = onPay,
                    onDecline = onDecline,
                    onCancel = onCancel,
                    onRequestPayment = onRequestPayment,
                )
            }
        }
    }
}
