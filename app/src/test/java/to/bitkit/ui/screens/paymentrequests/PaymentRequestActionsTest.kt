package to.bitkit.ui.screens.paymentrequests

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import com.synonym.paykit.Amount
import com.synonym.paykit.RequestId
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import to.bitkit.R
import to.bitkit.models.PubkyProfile
import to.bitkit.services.paykit.LegacyPaykitPayment
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
@RunWith(RobolectricTestRunner::class)
class PaymentRequestActionsTest {
    private companion object {
        const val PUBLIC_KEY = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        const val WARNING = "This payment may already have been paid."
        val CONTACT = PubkyProfile.placeholder(PUBLIC_KEY)
        val OLD_PAYMENT = LegacyPaykitPayment(PUBLIC_KEY, "0.00017", "btc", 0L, LegacyPaykitPayment.Kind.PAID, "Coffee")
        val REQUEST = PaymentRequestItem.from(
            PaykitIncomingRequest(
                id = RequestId(ByteArray(32), ByteArray(32)),
                payee = PUBLIC_KEY,
                amount = Amount("btc", "0.000025"),
                note = "Dinner",
                createdAtMs = 0,
                expiresAtMs = null,
                status = PaykitIncomingRequest.Status.PAYABLE,
                manualOnly = false,
            )
        )
    }

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `a card's buttons share one line at the default text size`() {
        setContent(fontScale = 1f) { PaymentRequestCard(request = REQUEST, contact = CONTACT) }

        assertSideBySide()
    }

    @Test
    fun `a card's buttons stack rather than break at double the text size`() {
        setContent(fontScale = 2f) { PaymentRequestCard(request = REQUEST, contact = CONTACT) }

        assertStacked()
    }

    @Test
    fun `the details' buttons share one line at the default text size`() {
        setContent(fontScale = 1f) { Details() }

        assertSideBySide()
    }

    @Test
    fun `the details' buttons stack rather than break at double the text size`() {
        setContent(fontScale = 2f) { Details() }

        assertStacked()
    }

    @Test
    fun `a card shows the whole warning that a payment may have been made at the default text size`() {
        setContent(fontScale = 1f) { CheckedCard() }

        assertFalse(isCutOff(WARNING))
    }

    @Test
    fun `a card shows the whole warning that a payment may have been made at double the text size`() {
        setContent(fontScale = 2f) { CheckedCard() }

        assertFalse(isCutOff(WARNING))
    }

    @Test
    fun `a paid card with a payment to check keeps its note on one line`() {
        val note = "Dinner and drinks ".repeat(14).trim()
        val paid = REQUEST.copy(
            statusRes = R.string.wallet__payment_request_needs_check,
            note = note,
            isPaid = true,
            payable = null,
        )
        // The history gives the note as the subtitle.
        setContent(fontScale = 1f) { PaymentRequestCard(request = paid, contact = CONTACT, subtitle = note) }

        assertEquals(1, lineCount(note))
    }

    @Test
    fun `a payment an allowance made says so however long its note is`() {
        val note = "Dinner and drinks ".repeat(14).trim()
        val payment = PaymentRequestItem.from("old", OLD_PAYMENT.copy(note = note, isAutoPaid = true))
        setContent(fontScale = 1f) { History(payment) }

        assertEquals(1, lineCount(note))
        assertTrue(isCutOff(note))
        assertFalse(layout(" · Auto-paid").hasVisualOverflow)
        assertTrue(bounds(" · Auto-paid").left >= bounds(note).right)
    }

    @Test
    fun `a payment an allowance made says so also at double the text size`() {
        val payment = PaymentRequestItem.from("old", OLD_PAYMENT.copy(isAutoPaid = true))
        setContent(fontScale = 2f) { History(payment) }

        assertFalse(layout(" · Auto-paid").hasVisualOverflow)
        assertTrue(bounds(" · Auto-paid").run { right > left })
    }

    @Test
    fun `only a payment an allowance made says so`() {
        setContent(fontScale = 1f) { History(PaymentRequestItem.from("old", OLD_PAYMENT)) }

        composeRule.onNodeWithText(OLD_PAYMENT.note).assertExists()
        composeRule.onNodeWithText("Auto-paid", substring = true).assertDoesNotExist()
    }

    @Test
    fun `the details of a payment of 3_2 take no tags`() {
        setContent(fontScale = 1f) { Details(PaymentRequestItem.from("old", OLD_PAYMENT)) }

        composeRule.onNodeWithText(OLD_PAYMENT.note).assertExists()
        composeRule.onNodeWithTag("PaymentRequestAddTag").assertDoesNotExist()
        composeRule.onNodeWithText("Tags", ignoreCase = true).assertDoesNotExist()
    }

    @Test
    fun `the details of a request take tags`() {
        setContent(fontScale = 1f) { Details() }

        composeRule.onNodeWithTag("PaymentRequestAddTag").assertExists()
        composeRule.onNodeWithText("Tags", ignoreCase = true).assertExists()
    }

    @Composable
    private fun History(request: PaymentRequestItem) =
        PaymentRequestCard(request = request, contact = CONTACT, subtitle = paymentRequestHistorySubtitle(request))

    @Composable
    private fun CheckedCard() {
        val checked = REQUEST.copy(statusRes = R.string.wallet__payment_request_needs_check, payable = null)
        PaymentRequestCard(request = checked, contact = CONTACT, subtitle = stringResource(checked.statusRes))
    }

    @Composable
    private fun Details(request: PaymentRequestItem = REQUEST) = IncomingPaymentRequestDetailsContent(
        request = request,
        contact = CONTACT,
        onBack = {},
        onPay = { _, _ -> },
        onDismiss = {},
    )

    private fun setContent(fontScale: Float, content: @Composable () -> Unit) = composeRule.setContent {
        CompositionLocalProvider(
            LocalDensity provides Density(LocalDensity.current.density, fontScale),
            LocalInspectionMode provides true,
        ) {
            AppThemeSurface { content() }
        }
    }

    private fun assertSideBySide() {
        assertEquals(1, lineCount("Dismiss"))
        assertEquals(bounds("Dismiss").top, bounds("Pay").top)
    }

    private fun assertStacked() {
        assertEquals(1, lineCount("Dismiss"))
        assertEquals(1, lineCount("Pay"))
        assertTrue(bounds("Pay").top >= bounds("Dismiss").bottom)
    }

    private fun bounds(text: String) = composeRule.onNodeWithText(text, useUnmergedTree = true)
        .getUnclippedBoundsInRoot()

    private fun lineCount(text: String): Int = layout(text).lineCount

    private fun isCutOff(text: String): Boolean = layout(text).run { isLineEllipsized(lineCount - 1) }

    private fun layout(text: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule.onNodeWithText(text, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }
}
