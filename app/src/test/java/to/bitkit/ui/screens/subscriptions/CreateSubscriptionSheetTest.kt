package to.bitkit.ui.screens.subscriptions

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.models.MethodId
import to.bitkit.models.PaykitPaymentRequestTargetsStatus
import to.bitkit.repositories.PaykitPaymentRequestTargets
import to.bitkit.ui.components.NumberPadType
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.AmountInputUiState
import to.bitkit.viewmodels.AmountInputViewModel
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class CreateSubscriptionSheetTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val state = MutableStateFlow(
        CreateSubscriptionUiState(
            receivingMethods = persistentListOf(MethodId.P2wpkh.rawValue, MethodId.Bolt11.rawValue),
        )
    )
    private val viewModel = mock<CreateSubscriptionViewModel> {
        on { contacts } doReturn MutableStateFlow(emptyList())
        on { targets } doReturn MutableStateFlow(
            PaykitPaymentRequestTargets(emptyList(), PaykitPaymentRequestTargetsStatus.Loaded)
        )
        on { uiState } doReturn state
    }
    private var isClosing by mutableStateOf(false)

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

    @Test
    fun `the system's Back leaves a proposal being sent for its details`() {
        show(isCreating = false)
        click("SubscriptionEditAmount")
        node("PaymentRequestAmountContinue").performScrollTo()
        click("PaymentRequestAmountContinue")
        node("SubscriptionName").performTextInput("Gym")
        click("SubscriptionChooseRecipient")
        node("SubscriptionPropose").assertExists()

        state.update { it.copy(isCreating = true) }
        composeRule.waitForIdle()
        composeRule.runOnIdle { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.waitForIdle()

        verify(viewModel).leaveProposal()
        node("CreateSubscription").assertExists()
    }

    @Test
    fun `a proposal being sent is left as its sheet begins to close`() {
        show(isCreating = true)
        verify(viewModel, never()).leaveProposal()

        composeRule.runOnIdle { isClosing = true }
        composeRule.waitForIdle()

        verify(viewModel).leaveProposal()
    }

    private fun node(tag: String): SemanticsNodeInteraction = composeRule.onNodeWithTag(tag)

    private fun click(tag: String) {
        // Two clicks within half a second count as one, also by the clock of the test.
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        node(tag).performClick()
        composeRule.waitForIdle()
    }

    private fun show(isCreating: Boolean) {
        state.update { it.copy(isCreating = isCreating) }
        val amountInputViewModel = mock<AmountInputViewModel> {
            on { uiState } doReturn MutableStateFlow(AmountInputUiState(sats = 1_000L, text = "1 000"))
            on { getPlaceholder(any()) } doReturn ""
            on { getNumberPadType(any()) } doReturn NumberPadType.INTEGER
        }
        composeRule.setContent {
            AppThemeSurface {
                CreateSubscriptionSheet(
                    onClose = {},
                    viewModel = viewModel,
                    amountInputViewModel = amountInputViewModel,
                    requestNotifications = {},
                    isClosing = isClosing,
                )
            }
        }
        composeRule.waitForIdle()
    }
}
