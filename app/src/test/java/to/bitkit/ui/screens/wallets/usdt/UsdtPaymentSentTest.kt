package to.bitkit.ui.screens.wallets.usdt

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.synonym.bitkitcore.UsdtDestination
import com.synonym.bitkitcore.UsdtQuote
import com.synonym.bitkitcore.UsdtTransfer
import com.synonym.bitkitcore.UsdtTransferStatus
import com.synonym.bitkitcore.usdtFormatAmount
import kotlinx.collections.immutable.persistentListOf
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mockStatic
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.repositories.UsdtWalletState
import to.bitkit.test.UsdtSpendingFixtures
import to.bitkit.ui.theme.AppThemeSurface

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class UsdtPaymentSentTest {
    @get:Rule
    val composeRule = createComposeRule()

    private var state by mutableStateOf(UsdtSendState(quote = quote, submitted = true, busy = true))
    private var wallet by mutableStateOf(wallet(UsdtTransferStatus.PENDING))

    @Test
    fun `a payment confirmed at once goes from its review to sent, with nothing in between`() = show {
        wallet = wallet(UsdtTransferStatus.CONFIRMED)
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithTag("UsdtConfirm").assertIsDisplayed()
        composeRule.onNodeWithTag("UsdtSendSuccess").assertDoesNotExist()

        state = state.copy(busy = false)
        composeRule.mainClock.advanceTimeByFrame()

        composeRule.onNodeWithTag("UsdtSendSuccess").assertIsDisplayed()
        composeRule.onNodeWithTag("UsdtConfirm").assertDoesNotExist()
        composeRule.onNodeWithText("Payment submitted").assertDoesNotExist()
    }

    @Test
    fun `a payment confirmed later goes from submitted to sent as it is confirmed`() = show {
        state = state.copy(busy = false)
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithText("Payment submitted").assertIsDisplayed()
        composeRule.onNodeWithTag("UsdtSendSuccess").assertDoesNotExist()

        wallet = wallet(UsdtTransferStatus.CONFIRMED)
        composeRule.mainClock.advanceTimeByFrame()

        composeRule.onNodeWithTag("UsdtSendSuccess").assertIsDisplayed()
        composeRule.onNodeWithText("Payment submitted").assertDoesNotExist()
    }

    private fun show(block: () -> Unit) {
        mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")).use { core ->
            core.`when`<String> { usdtFormatAmount(AMOUNT) }.thenReturn("5.00")
            composeRule.mainClock.autoAdvance = false
            composeRule.setContent {
                AppThemeSurface {
                    UsdtPaymentContent(
                        wallet = wallet,
                        state = state,
                        page = UsdtPage.AMOUNT,
                        recipient = quote.recipient,
                        amount = "5",
                        destination = UsdtDestination.ARBITRUM,
                        onRecipientChange = {},
                        onAmountChange = {},
                        onRecipientContinue = {},
                        onPageChange = {},
                        onBack = {},
                        onReview = {},
                        onConfirm = {},
                        onDone = {},
                    )
                }
            }
            block()
        }
    }

    private companion object {
        const val AMOUNT = 5_000_000uL

        val quote = UsdtQuote(
            id = "payment",
            recipient = UsdtSpendingFixtures.RECIPIENT,
            destination = UsdtDestination.ARBITRUM,
            bridgeProvider = null,
            amount = AMOUNT,
            receivedAmount = AMOUNT,
            maximumFee = 100_000uL,
            expiresAt = 100u,
        )

        fun wallet(status: UsdtTransferStatus) = UsdtWalletState(
            transfers = persistentListOf(
                UsdtTransfer(
                    id = quote.id, sender = null, txHash = null, userOperationHash = null, bridgeGuid = null,
                    orchestra = null, recipient = quote.recipient, destination = quote.destination,
                    amount = quote.amount, receivedAmount = quote.receivedAmount, fee = null, isIncoming = false,
                    status = status, timestamp = 1u,
                )
            )
        )
    }
}
