package to.bitkit.ui.screens.wallets.send

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import com.synonym.bitkitcore.LightningInvoice
import com.synonym.bitkitcore.NetworkType
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.R
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.SendMethod
import to.bitkit.viewmodels.SendUiState

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class SendConfirmRequestNoteTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val caption = ApplicationProvider.getApplicationContext<android.content.Context>()
        .getString(R.string.wallet__note)
        .uppercase()

    @Test
    fun `a request's note that the invoice holds cleaned is shown once`() {
        // A line break and a family joined from three emoji.
        render(
            note = "Dinner\n\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67",
            description = "Dinner \uD83D\uDC68\uD83D\uDC69\uD83D\uDC67",
        )

        composeRule.onNodeWithTag("PaymentRequestInvoiceNote").assertExists()
        composeRule.onNodeWithText(caption).assertDoesNotExist()
    }

    @Test
    fun `an invoice that says something else than the request's note is shown beside it`() {
        render(note = "Dinner", description = "Order 1a2b3c4d")

        composeRule.onNodeWithTag("PaymentRequestInvoiceNote").assertExists()
        composeRule.onNodeWithText(caption).assertExists()
        composeRule.onNodeWithText("Order 1a2b3c4d").assertExists()
    }

    private fun render(note: String, description: String) {
        val uiState = SendUiState(
            amount = 2_000u,
            isAmountInputValid = true,
            payMethod = SendMethod.LIGHTNING,
            isPaymentRequest = true,
            paymentRequestNote = note,
            decodedInvoice = LightningInvoice(
                bolt11 = "lnbcrt1request",
                paymentHash = ByteArray(0),
                amountSatoshis = 2_000u,
                timestampSeconds = 0u,
                expirySeconds = 3600u,
                isExpired = false,
                networkType = NetworkType.REGTEST,
                payeeNodeId = null,
                description = description,
            ),
        )
        composeRule.setContent {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                AppThemeSurface {
                    SendConfirmContent(
                        uiState = uiState,
                        isNodeRunning = true,
                        isLoading = false,
                        showBiometrics = false,
                        initialShowDetails = true,
                        modifier = Modifier.sheetHeight()
                    )
                }
            }
        }
    }
}
