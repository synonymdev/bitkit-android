package to.bitkit.ui.screens.wallets.send

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import com.synonym.bitkitcore.LnurlPayData
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.R
import to.bitkit.ext.ellipsisMiddle
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.LnurlParams
import to.bitkit.viewmodels.PaykitRouteUi
import to.bitkit.viewmodels.SendMethod
import to.bitkit.viewmodels.SendUiState

@RunWith(RobolectricTestRunner::class)
class SendConfirmLnurlOnchainTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Config(sdk = [34], qualifiers = "w411dp-h891dp")
    @Test
    fun `an onchain payment to a contact with an lnurl confirms with the onchain details`() {
        render(
            SendUiState(
                amount = 6_000u,
                address = ADDRESS,
                isAmountInputValid = true,
                payMethod = SendMethod.ONCHAIN,
                lnurl = LnurlParams.LnurlPay(LNURL),
            ),
        )
        val lnurlTitle = ApplicationProvider.getApplicationContext<android.content.Context>()
            .getString(R.string.wallet__lnurl_p_title)

        composeRule.onNodeWithText(lnurlTitle).assertDoesNotExist()
        composeRule.onNodeWithTag("SendConfirmToggleDetails").assertExists()
        composeRule.onNodeWithTag("ReviewUri").assertTextEquals(ADDRESS)
    }

    @Config(sdk = [34], qualifiers = "w411dp-h891dp")
    @Test
    fun `a withdrawal from spending to a contact with an lnurl confirms to its onchain address`() {
        render(
            SendUiState(
                amount = 2_000u,
                isAmountInputValid = true,
                payMethod = SendMethod.LIGHTNING,
                lightningFeeSats = 300,
                address = ADDRESS,
                paykitRoute = PaykitRouteUi(
                    lnurl = LnurlParams.LnurlPay(LNURL.copy(commentAllowed = 100u)),
                    onchainSats = 2_000u,
                    spendingOnchain = PaykitRouteUi.SpendingOnchain(feeSats = 300u),
                ),
            ),
        )

        composeRule.onNodeWithTag("ReviewSwapRoute").assertDoesNotExist()
        composeRule.onNodeWithTag("ReviewUri").assertTextEquals(ADDRESS)
    }

    @Config(sdk = [34], qualifiers = "w411dp-h891dp")
    @Test
    fun `a withdrawal from spending to a contact with an lnurl shows tags and no lnurl comment`() {
        render(
            SendUiState(
                amount = 2_000u,
                isAmountInputValid = true,
                payMethod = SendMethod.LIGHTNING,
                lightningFeeSats = 300,
                address = ADDRESS,
                paykitRoute = PaykitRouteUi(
                    lnurl = LnurlParams.LnurlPay(LNURL.copy(commentAllowed = 100u)),
                    onchainSats = 2_000u,
                    spendingOnchain = PaykitRouteUi.SpendingOnchain(feeSats = 300u),
                ),
            ),
        )

        composeRule.onNodeWithTag("ReviewSwapRoute").assertDoesNotExist()
        composeRule.onNodeWithTag("CommentInput").assertDoesNotExist()
        composeRule.onNodeWithTag("TagsAddSend").assertExists()
    }

    @Config(sdk = [34], qualifiers = "w411dp-h891dp")
    @Test
    fun `a swap shows its provider's contact name`() {
        renderSwap(providerName = "Swapper")

        composeRule.onNodeWithTag("ReviewSwapRoute").assertTextEquals("Pubky Swaps · Swapper")
    }

    @Config(sdk = [34], qualifiers = "w411dp-h891dp")
    @Test
    fun `a swap of a provider without a name shows its shortened key`() {
        renderSwap(providerName = " ")

        composeRule.onNodeWithTag("ReviewSwapRoute")
            .assertTextEquals("Pubky Swaps · ${PROVIDER.ellipsisMiddle(PROVIDER_LENGTH)}")
    }

    private fun renderSwap(providerName: String?) = render(
        SendUiState(
            amount = 2_000u,
            isAmountInputValid = true,
            payMethod = SendMethod.LIGHTNING,
            lightningFeeSats = 300,
            address = ADDRESS,
            paykitRoute = PaykitRouteUi(
                onchainSats = 2_000u,
                spendingOnchain = PaykitRouteUi.SpendingOnchain(300u, PROVIDER, providerName),
            ),
        ),
    )

    private fun render(uiState: SendUiState) {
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

    private companion object {
        const val ADDRESS = "bcrt1qkgfgyxyqhvkdqh04sklnzxphmcds6vft6y7h0r"
        const val PROVIDER = "3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        const val PROVIDER_LENGTH = 12
        val LNURL = LnurlPayData(
            uri = "lnurl1mixedcontact",
            callback = "https://example.com/pay",
            minSendable = 5_000_000u,
            maxSendable = 100_000_000u,
            metadataStr = "[]",
            commentAllowed = null,
            allowsNostr = false,
            nostrPubkey = null,
        )
    }
}
