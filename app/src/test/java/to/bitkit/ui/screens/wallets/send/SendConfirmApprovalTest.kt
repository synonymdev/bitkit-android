package to.bitkit.ui.screens.wallets.send

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.ui.LocalSettingsViewModel
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.SendEvent
import to.bitkit.viewmodels.SendMethod
import to.bitkit.viewmodels.SendUiState
import to.bitkit.viewmodels.SettingsViewModel
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class SendConfirmApprovalTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `a node stop during a released swipe ends its approval`() {
        var isNodeRunning by mutableStateOf(true)
        val state = SendUiState(
            address = "bcrt1qtest",
            amount = 50_000u,
            isAmountInputValid = true,
            payMethod = SendMethod.ONCHAIN,
        )
        val released = mutableListOf<SendUiState>()
        val approvals = mutableListOf<Boolean>()
        val settings = mock<SettingsViewModel> {
            on { isPinEnabled } doReturn MutableStateFlow(false)
            on { isPinForPaymentsEnabled } doReturn MutableStateFlow(false)
            on { isBiometricEnabled } doReturn MutableStateFlow(false)
        }
        composeRule.setContent {
            CompositionLocalProvider(
                LocalInspectionMode provides true,
                LocalSettingsViewModel provides settings,
            ) {
                AppThemeSurface {
                    SendConfirmScreen(
                        savedStateHandle = SavedStateHandle(),
                        uiState = state,
                        isNodeRunning = isNodeRunning,
                        canAutoStart = true,
                        canGoBack = true,
                        onBack = {},
                        onEvent = {},
                        onClickAddTag = {},
                        onClickTag = {},
                        onNavigateToPin = {},
                        onApprovalChange = { approvals += it },
                        onSwipeRelease = { released.add(it) },
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithTag("GRAB").performTouchInput {
            down(center)
            // Past the threshold but short of the end, so the rest is animated
            repeat(10) { moveBy(Offset(x = width * 0.27f, y = 0f)) }
            up()
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(listOf(state), released)
        assertEquals(true, approvals.last())

        composeRule.runOnUiThread { isNodeRunning = false }
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()

        assertEquals(false, approvals.last())
    }

    @Test
    fun `a first payment refused for now comes back to the user, whose swipe is no automatic payment`() {
        val handle = SavedStateHandle()
        var state by mutableStateOf(
            SendUiState(
                bolt11 = "lnbcrt1first",
                amount = 2_000u,
                isAmountInputValid = true,
                payMethod = SendMethod.LIGHTNING,
                isInitialSubscriptionPayment = true,
                initialSubscriptionPaymentAutoStartPending = true,
            )
        )
        val events = mutableListOf<SendEvent>()
        val settings = mock<SettingsViewModel> {
            on { isPinEnabled } doReturn MutableStateFlow(false)
            on { isPinForPaymentsEnabled } doReturn MutableStateFlow(false)
            on { isBiometricEnabled } doReturn MutableStateFlow(false)
        }
        composeRule.setContent {
            CompositionLocalProvider(
                LocalInspectionMode provides true,
                LocalSettingsViewModel provides settings,
            ) {
                AppThemeSurface {
                    SendConfirmScreen(
                        savedStateHandle = handle,
                        uiState = state,
                        isNodeRunning = true,
                        canAutoStart = true,
                        canGoBack = true,
                        onBack = {},
                        onEvent = {
                            events += it
                            if (it == SendEvent.StartInitialSubscriptionPayment) {
                                state = state.copy(initialSubscriptionPaymentAutoStartPending = false)
                            }
                        },
                        onClickAddTag = {},
                        onClickTag = {},
                        onNavigateToPin = {},
                        isSwipeRunning = true,
                        autoPayContent = { Box(Modifier.testTag("AutoPay")) },
                    )
                }
            }
        }
        composeRule.waitForIdle()
        assertEquals(listOf<SendEvent>(SendEvent.StartInitialSubscriptionPayment), events)
        composeRule.onNodeWithTag("AutoPay").assertExists()

        composeRule.runOnUiThread { handle[SEND_CONFIRM_RESET_RESULT_KEY] = true }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("AutoPay").assertDoesNotExist()

        composeRule.onNodeWithTag("GRAB").performTouchInput {
            down(center)
            repeat(10) { moveBy(Offset(x = width * 0.5f, y = 0f)) }
            up()
        }
        composeRule.waitUntil { SendEvent.SwipeToPay in events }
        composeRule.onNodeWithTag("AutoPay").assertDoesNotExist()
    }
}
