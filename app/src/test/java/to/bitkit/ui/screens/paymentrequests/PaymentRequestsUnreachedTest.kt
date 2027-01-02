package to.bitkit.ui.screens.paymentrequests

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.R
import to.bitkit.services.paykit.LegacyPaykitPayment
import to.bitkit.ui.screens.subscriptions.WalletUnreached
import to.bitkit.ui.theme.AppThemeSurface

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class PaymentRequestsUnreachedTest {
    private companion object {
        const val PAYEE = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        const val LOADING = "PaymentRequestsLoading"
        const val EMPTY = "PaymentRequestsEmptyIllustration"
    }

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `payments say when the wallet couldn't open only while there is nothing to show`() {
        var uiState by mutableStateOf(PaymentRequestsUiState())
        var isUnreached by mutableStateOf(false)
        val unreachedState = @Composable { WalletUnreached(isWorking = false, onClickTryAgain = {}) }
        composeRule.setContent {
            AppThemeSurface {
                PaymentRequestsContent(
                    uiState = uiState,
                    contacts = persistentListOf(),
                    onBack = {},
                    onPay = {},
                    onDismiss = {},
                    onRequestPayment = {},
                    onDetails = {},
                    walletUnreached = unreachedState.takeIf { isUnreached },
                )
            }
        }
        val unreached = composeRule.activity.getString(R.string.pubky_auth__identity_unavailable_desc)
        composeRule.onNodeWithTag(LOADING).assertExists()
        composeRule.onNodeWithText(unreached).assertDoesNotExist()

        isUnreached = true
        composeRule.onNodeWithText(unreached).assertExists()
        composeRule.onNodeWithTag(LOADING).assertDoesNotExist()
        composeRule.onNodeWithTag(EMPTY).assertDoesNotExist()
        composeRule.onNodeWithTag("PaymentRequestCreate").assertExists()

        val payment = LegacyPaykitPayment(PAYEE, "5", "usd", 1L, LegacyPaykitPayment.Kind.PAID)
        uiState = PaymentRequestsUiState(legacyPayments = persistentMapOf("old" to payment))
        composeRule.onNodeWithTag("PaymentRequestRow-old").assertExists()
        composeRule.onNodeWithText(unreached).assertDoesNotExist()

        uiState = PaymentRequestsUiState(hasLoaded = true)
        composeRule.onNodeWithTag(EMPTY).assertExists()
        composeRule.onNodeWithText(unreached).assertDoesNotExist()
    }
}
