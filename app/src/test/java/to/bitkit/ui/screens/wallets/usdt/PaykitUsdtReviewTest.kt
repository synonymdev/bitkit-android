package to.bitkit.ui.screens.wallets.usdt

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.synonym.bitkitcore.UsdtDestination
import com.synonym.bitkitcore.UsdtQuote
import com.synonym.bitkitcore.usdtFormatAmount
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.R
import to.bitkit.data.SettingsData
import to.bitkit.ext.nowTimestamp
import to.bitkit.repositories.UsdtWalletState
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.AppViewModel
import to.bitkit.viewmodels.SanityWarning
import to.bitkit.viewmodels.SendUiState
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class PaykitUsdtReviewTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `a request that no longer takes usdt asks for no other quote while its review closes`() {
        val state = MutableStateFlow(UsdtSendState(busy = true))
        val viewModel = mock<UsdtViewModel>()
        whenever(viewModel.wallet).thenReturn(MutableStateFlow(UsdtWalletState()))
        whenever(viewModel.settings).thenReturn(MutableStateFlow(SettingsData()))
        whenever(viewModel.state).thenReturn(state)
        var uiState by mutableStateOf(
            SendUiState(isPaymentRequest = true, paykitUsesUsdt = true, paykitAmount = "5", usdtRecipient = "0xabc"),
        )
        composeRule.setContent {
            AppThemeSurface {
                PaykitUsdtReview(
                    uiState = uiState,
                    app = mock(),
                    onBack = {},
                    onDone = {},
                    onLockChange = {},
                    viewModel = viewModel,
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.runOnUiThread {
            uiState = uiState.copy(paykitUsesUsdt = false, usdtRecipient = null)
            state.value = UsdtSendState()
        }
        composeRule.waitForIdle()

        verify(viewModel, never()).quote(any(), any(), any(), any(), any())
    }

    @Test
    fun `a review on its way out asks for no other quote once its own ran out`() {
        val state = MutableStateFlow(UsdtSendState(busy = true))
        val viewModel = mock<UsdtViewModel>()
        whenever(viewModel.wallet).thenReturn(MutableStateFlow(UsdtWalletState()))
        whenever(viewModel.settings).thenReturn(MutableStateFlow(SettingsData()))
        whenever(viewModel.state).thenReturn(state)
        val request = SendUiState(isPaymentRequest = true, paykitAmount = "5")
        val usdt = request.copy(paykitUsesUsdt = true, usdtRecipient = "0xabc")
        var uiState by mutableStateOf(usdt)
        composeRule.setContent {
            AppThemeSurface {
                PaykitUsdtReview(
                    uiState = uiState,
                    app = mock(),
                    onBack = {},
                    onDone = {},
                    onLockChange = {},
                    viewModel = viewModel,
                )
            }
        }
        composeRule.waitForIdle()

        for (next in listOf(usdt.copy(paykitUsesUsdt = false), request)) {
            composeRule.runOnUiThread {
                uiState = next
                state.value = UsdtSendState(error = R.string.usdt__error_expired)
            }
            composeRule.waitForIdle()
            ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
            composeRule.onNodeWithTag("UsdtRetryQuote").performClick()
            composeRule.waitForIdle()
            composeRule.runOnUiThread { state.value = UsdtSendState(busy = true) }
            composeRule.waitForIdle()
        }

        verify(viewModel, never()).requote(any(), any(), any())
        verify(viewModel, never()).quote(any(), any(), any(), any(), any())
    }

    @Test
    fun `the result shows once the payment was submitted, until the review closes`() {
        val state = MutableStateFlow(UsdtSendState(busy = true))
        val viewModel = mock<UsdtViewModel>()
        whenever(viewModel.wallet).thenReturn(MutableStateFlow(UsdtWalletState()))
        whenever(viewModel.settings).thenReturn(MutableStateFlow(SettingsData()))
        whenever(viewModel.state).thenReturn(state)
        val app = mock<AppViewModel>()
        var isShown by mutableStateOf(true)
        composeRule.setContent {
            AppThemeSurface {
                if (isShown) {
                    PaykitUsdtReview(
                        uiState = SendUiState(paykitUsesUsdt = true, paykitAmount = "5", usdtRecipient = "0xabc"),
                        app = app,
                        onBack = {},
                        onDone = {},
                        onLockChange = {},
                        viewModel = viewModel,
                    )
                }
            }
        }
        composeRule.waitForIdle()
        verify(app, never()).onPaymentResultShown(true)

        composeRule.runOnUiThread { state.value = UsdtSendState(submitted = true) }
        composeRule.waitForIdle()
        val order = inOrder(app)
        order.verify(app).onPaymentResultShown(true)

        composeRule.runOnUiThread { isShown = false }
        composeRule.waitForIdle()
        order.verify(app).onPaymentResultShown(false)
    }

    @Test
    fun `a first payment left at its warning or PIN is the user's from then on, and no quote of it looks automatic`() {
        val state = MutableStateFlow(UsdtSendState(busy = true))
        val viewModel = mock<UsdtViewModel>()
        whenever(viewModel.wallet).thenReturn(MutableStateFlow(UsdtWalletState()))
        whenever(viewModel.settings).thenReturn(MutableStateFlow(SettingsData()))
        whenever(viewModel.state).thenReturn(state)
        val app = mock<AppViewModel>()
        whenever(app.takeInitialSubscriptionPaymentStart()).thenReturn(true)
        var review by mutableIntStateOf(0)
        lateinit var back: OnBackPressedDispatcher
        composeRule.setContent {
            back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            AppThemeSurface {
                key(review) {
                    PaykitUsdtReview(
                        uiState = SendUiState(paykitUsesUsdt = true, paykitAmount = "5", usdtRecipient = "0xabc"),
                        app = app,
                        onBack = {},
                        onDone = {},
                        onLockChange = {},
                        viewModel = viewModel,
                        autoPayContent = { Box(Modifier.testTag("AutoPay")) },
                    )
                }
            }
        }
        val left = listOf(
            UsdtSendState(warning = SanityWarning.VALUE_OVER_100_USD) to {
                ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
                composeRule.onNodeWithTag("DialogCancel").performClick()
                verify(viewModel).dismissWarning()
            },
            UsdtSendState(authenticationRequired = true) to {
                composeRule.runOnIdle { back.onBackPressed() }
                composeRule.waitForIdle()
                verify(viewModel).cancelAuthentication()
            },
        )
        for ((asked, leave) in left) {
            composeRule.runOnUiThread {
                review++
                state.value = UsdtSendState(busy = true)
            }
            composeRule.onNodeWithTag("AutoPay").assertExists()

            composeRule.runOnUiThread { state.value = asked }
            composeRule.waitForIdle()
            leave()
            // Another quote, as once the one shown ran out.
            composeRule.runOnUiThread { state.value = UsdtSendState(busy = true) }

            composeRule.onNodeWithTag("AutoPay").assertDoesNotExist()
        }
    }

    @Test
    fun `a first payment that didn't go out by itself is the user's, and no other quote of it looks automatic`() {
        val state = MutableStateFlow(UsdtSendState(busy = true))
        val viewModel = mock<UsdtViewModel>()
        whenever(viewModel.wallet).thenReturn(MutableStateFlow(UsdtWalletState()))
        whenever(viewModel.settings).thenReturn(MutableStateFlow(SettingsData()))
        whenever(viewModel.state).thenReturn(state)
        val app = mock<AppViewModel>()
        whenever(app.takeInitialSubscriptionPaymentStart()).thenReturn(true)
        var review by mutableIntStateOf(0)
        composeRule.setContent {
            AppThemeSurface {
                key(review) {
                    PaykitUsdtReview(
                        uiState = SendUiState(paykitUsesUsdt = true, paykitAmount = "5", usdtRecipient = "0xabc"),
                        app = app,
                        onBack = {},
                        onDone = {},
                        onLockChange = {},
                        viewModel = viewModel,
                        autoPayContent = { Box(Modifier.testTag("AutoPay")) },
                    )
                }
            }
        }
        // The quote ran out, or the payee is paid elsewhere now.
        val unpaid = listOf(UsdtSendState(error = R.string.usdt__error_expired), UsdtSendState())
        for (failed in unpaid) {
            composeRule.runOnUiThread {
                review++
                state.value = UsdtSendState(busy = true)
            }
            composeRule.onNodeWithTag("AutoPay").assertExists()

            // The quote itself, which needs Bitkit Core to show, stays behind the PIN.
            composeRule.runOnUiThread { state.value = UsdtSendState(quote = quote, authenticationRequired = true) }
            composeRule.waitForIdle()
            composeRule.runOnUiThread { state.value = failed }
            composeRule.waitForIdle()
            // Another quote.
            composeRule.runOnUiThread { state.value = UsdtSendState(busy = true) }

            composeRule.onNodeWithTag("AutoPay").assertDoesNotExist()
        }
        verify(viewModel, times(2)).confirm()
    }

    @Test
    fun `nothing can be swiped but the review can be left while a switch to another balance loads`() {
        val viewModel = mock<UsdtViewModel>()
        whenever(viewModel.wallet).thenReturn(MutableStateFlow(UsdtWalletState()))
        whenever(viewModel.settings).thenReturn(MutableStateFlow(SettingsData()))
        whenever(viewModel.state).thenReturn(MutableStateFlow(UsdtSendState(quote = quote)))
        val request = SendUiState(
            isPaymentRequest = true,
            paykitUsesUsdt = true,
            paykitAmount = "5",
            usdtRecipient = "0xabc",
        )
        var uiState by mutableStateOf(request.copy(isFundingSourceLoading = true))
        var backs = 0
        fun swipe() {
            composeRule.onNodeWithTag("GRAB").performTouchInput {
                down(center)
                repeat(12) { moveBy(Offset(x = width * 0.5f, y = 0f)) }
                up()
            }
            composeRule.waitForIdle()
        }
        mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")).use { core ->
            core.`when`<String> { usdtFormatAmount(5_000_000u) }.thenReturn("5")
            composeRule.setContent {
                AppThemeSurface {
                    PaykitUsdtReview(
                        uiState = uiState,
                        app = mock(),
                        onBack = { backs++ },
                        onDone = {},
                        onLockChange = {},
                        viewModel = viewModel,
                    )
                }
            }
            swipe()
            verify(viewModel, never()).confirm()
            // Savings was taken over and its fee still loads, with this review on screen.
            composeRule.runOnUiThread { uiState = request.copy(paykitUsesUsdt = false) }
            composeRule.waitForIdle()
            swipe()
            verify(viewModel, never()).confirm()
            ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
            composeRule.onNodeWithTag("NavigationBack").performClick()
            assertEquals(1, backs)

            composeRule.runOnUiThread { uiState = request }
            composeRule.waitForIdle()
            swipe()
            verify(viewModel).confirm()
        }
    }

    private val quote = UsdtQuote(
        id = "payment",
        recipient = "0xabc",
        destination = UsdtDestination.ARBITRUM,
        bridgeProvider = null,
        amount = 5_000_000u,
        receivedAmount = 5_000_000u,
        maximumFee = 20u,
        expiresAt = nowTimestamp().epochSecond.toULong() + 120u,
    )
}
