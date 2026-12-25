package to.bitkit.ui.screens.subscriptions

import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.models.MethodId
import to.bitkit.models.PaykitPaymentRequestTargetsStatus
import to.bitkit.repositories.PaykitPaymentRequestTargets
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.AmountInputViewModel
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class CreateSubscriptionSheetTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `the details of a proposal can be changed`() {
        show(isCreating = false)

        click("SubscriptionAccept-savings")

        node("SubscriptionAccept-savings").assertIsNotSelected()
        node("SubscriptionName").assertIsEnabled()
        node("SubscriptionDescription").assertIsEnabled()
    }

    @Test
    fun `a proposal being sent keeps the details it is sent with`() {
        show(isCreating = true)

        click("SubscriptionAccept-savings")
        click("SubscriptionEditAmount")

        // Still on the details, with the same ways to pay.
        node("SubscriptionAccept-savings").assertIsSelected()
        node("SubscriptionName").assertIsNotEnabled()
        node("SubscriptionDescription").assertIsNotEnabled()
    }

    private fun node(tag: String): SemanticsNodeInteraction = composeRule.onNodeWithTag(tag)

    private fun click(tag: String) {
        // Two clicks within half a second count as one, also by the clock of the test.
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        node(tag).performClick()
        composeRule.waitForIdle()
    }

    private fun show(isCreating: Boolean) {
        val state = CreateSubscriptionUiState(
            receivingMethods = persistentListOf(MethodId.P2wpkh.rawValue, MethodId.Bolt11.rawValue),
            isCreating = isCreating,
        )
        val targets = PaykitPaymentRequestTargets(emptyList(), PaykitPaymentRequestTargetsStatus.Loaded)
        val viewModel = mock<CreateSubscriptionViewModel> {
            on { contacts } doReturn MutableStateFlow(emptyList())
            on { this.targets } doReturn MutableStateFlow(targets)
            on { uiState } doReturn MutableStateFlow(state)
        }
        val amountInputViewModel = mock<AmountInputViewModel>()
        composeRule.setContent {
            AppThemeSurface {
                CreateSubscriptionSheet(
                    onClose = {},
                    viewModel = viewModel,
                    amountInputViewModel = amountInputViewModel,
                    requestNotifications = {},
                )
            }
        }
        composeRule.waitForIdle()
    }
}
