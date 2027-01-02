package to.bitkit.ui.screens.paymentrequests

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitPaymentRequestDraft
import to.bitkit.ui.components.NumberPadType
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.AmountInputUiState
import to.bitkit.viewmodels.AmountInputViewModel
import kotlin.time.Clock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class PaymentRequestAmountRestoreTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `a screen shown again has the dollar amount changed meanwhile`() {
        var isShown by mutableStateOf(true)
        var draft by mutableStateOf(draft("1.50"))
        val amountInputViewModel = mock<AmountInputViewModel> {
            on { uiState } doReturn MutableStateFlow(AmountInputUiState())
            on { getPlaceholder(any()) } doReturn ""
            on { getNumberPadType(any()) } doReturn NumberPadType.INTEGER
        }
        composeRule.setContent {
            val holder = rememberSaveableStateHolder()
            AppThemeSurface {
                if (isShown) {
                    holder.SaveableStateProvider("amount") {
                        PaymentRequestAmountContent(
                            amountInputViewModel = amountInputViewModel,
                            initialDraft = draft,
                            contact = null,
                            onBack = {},
                            onContinue = {},
                        )
                    }
                }
            }
        }
        assertAmount("1.50")

        composeRule.runOnIdle { isShown = false }
        composeRule.runOnIdle { draft = draft("2.75") }
        composeRule.runOnIdle { isShown = true }

        assertAmount("2.75")
    }

    private fun assertAmount(value: String) {
        composeRule.waitForIdle()
        // The field of the other denomination is laid out as well, without this text.
        composeRule.onNode(
            hasTestTag("PaymentRequestAmountField") and hasAnyDescendant(hasText(value, substring = true)),
            useUnmergedTree = true,
        ).assertExists()
    }

    private fun draft(dollars: String) = PaykitPaymentRequestDraft(
        amount = PaykitAmount.parseInput(PaykitAsset.USD, dollars),
        note = "",
        expiresAt = Clock.System.now(),
    )
}
