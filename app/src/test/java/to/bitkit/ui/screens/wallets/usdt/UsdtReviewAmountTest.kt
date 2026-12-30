package to.bitkit.ui.screens.wallets.usdt

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.synonym.bitkitcore.UsdtDestination
import com.synonym.bitkitcore.UsdtQuote
import com.synonym.bitkitcore.usdtFormatAmount
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mockStatic
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.repositories.UsdtWalletState
import to.bitkit.repositories.toUsdtSpendingQuote
import to.bitkit.test.UsdtSpendingFixtures
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class UsdtReviewAmountTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `the review shows exactly what is paid, in its header and its details, and rounds the fee`() {
        mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")).use { core ->
            core.`when`<String> { usdtFormatAmount(AMOUNT) }.thenReturn("5.004321")
            var state by mutableStateOf(UsdtSendState())
            composeRule.setContent {
                AppThemeSurface {
                    UsdtPaymentContent(
                        wallet = UsdtWalletState(),
                        state = state,
                        page = UsdtPage.AMOUNT,
                        recipient = quote.recipient,
                        amount = "5.004321",
                        destination = UsdtDestination.ARBITRUM,
                        onRecipientChange = {},
                        onAmountChange = {},
                        onRecipientContinue = {},
                        onPageChange = {},
                        onBack = {},
                        onReview = {},
                        onConfirm = {},
                        onDone = {},
                        amountEditable = false,
                        isPaymentRequest = true,
                    )
                }
            }
            // The header and "Payment", and what the recipient gets where that is all of it.
            val reviews = listOf(
                UsdtSendState(quote = quote) to 2,
                UsdtSendState(quote = bridgedQuote) to 3,
                UsdtSendState(spendingQuote = spendingQuote(receives = AMOUNT - FEE)) to 2,
                UsdtSendState(spendingQuote = spendingQuote(receives = AMOUNT)) to 3,
            )
            for ((review, shownExactly) in reviews) {
                composeRule.runOnUiThread { state = review }
                composeRule.onAllNodesWithText("5.004321").assertCountEquals(1)

                // Buttons drop clicks closer together than their debounce, which a fresh test clock always is.
                ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
                composeRule.onNodeWithTag("UsdtReviewDetails").performScrollTo().performClick()

                composeRule.onAllNodesWithText("5.004321", substring = true).assertCountEquals(shownExactly)
                composeRule.onAllNodesWithText("0.13", substring = true).assertCountEquals(1)
            }
        }
    }

    private val quote = UsdtQuote(
        id = "payment",
        recipient = UsdtSpendingFixtures.RECIPIENT,
        destination = UsdtDestination.ARBITRUM,
        bridgeProvider = null,
        amount = AMOUNT,
        receivedAmount = AMOUNT,
        maximumFee = FEE,
        expiresAt = 100u,
    )

    private val bridgedQuote = quote.copy(id = "bridged", destination = UsdtDestination.ETHEREUM)

    private fun spendingQuote(receives: ULong) = UsdtSpendingFixtures
        .prepared(estimatedOut = receives.toLong(), feeAmount = FEE.toLong())
        .toUsdtSpendingQuote(UsdtSpendingFixtures.RECIPIENT, UsdtDestination.ARBITRUM, AMOUNT, isMaximum = false)
        .copy(id = "$receives")

    private companion object {
        const val AMOUNT = 5_004_321uL
        const val FEE = 125_678uL
    }
}
