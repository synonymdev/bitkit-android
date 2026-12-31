package to.bitkit.ui.screens.wallets.send

import android.hardware.biometrics.BiometricManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.SavedStateHandle
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.ui.LocalAppViewModel
import to.bitkit.ui.LocalSettingsViewModel
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.AppViewModel
import to.bitkit.viewmodels.OnchainFeeUi
import to.bitkit.viewmodels.SendEvent
import to.bitkit.viewmodels.SendMethod
import to.bitkit.viewmodels.SendUiState
import to.bitkit.viewmodels.SettingsViewModel
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class SendConfirmApprovalTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val reviewed = SendUiState(
        address = "bcrt1qreviewed",
        amount = 50_000u,
        isAmountInputValid = true,
        payMethod = SendMethod.ONCHAIN,
    )
    private val opened = reviewed.copy(session = 1L, address = "bcrt1qopened")
    private var shown by mutableStateOf(reviewed)
    private var isNodeRunning by mutableStateOf(true)
    private val released = mutableListOf<SendUiState>()
    private val approvals = mutableListOf<Boolean>()
    private val events = mutableListOf<SendEvent>()
    private var isLocked = false
    private var onEvent: () -> Unit = {}
    private var addTagClicks = 0

    @Test
    fun `a node stop during a released swipe ends its approval`() {
        releaseSwipe()

        composeRule.runOnUiThread { isNodeRunning = false }
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()

        assertEquals(false, approvals.last())
    }

    @Test
    fun `a released swipe opens no Add Tag while it ends`() {
        renderSend()
        click("SendConfirmToggleDetails")
        composeRule.onNodeWithTag("TagsAddSend").performScrollTo()
        click("TagsAddSend")
        assertEquals(1, addTagClicks)

        releaseSwipeOnScreen()
        click("TagsAddSend")

        assertEquals(1, addTagClicks)
        assertEquals(emptyList(), events, "The swipe is still ending")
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
        composeRule.waitUntil { events.any { it is SendEvent.SwipeToPay } }
        composeRule.onNodeWithTag("AutoPay").assertDoesNotExist()
    }

    @Test
    fun `a first payment with its own review asks for the payment alone, as the user has subscribed`() {
        shown = reviewed.copy(isInitialSubscriptionPayment = true)

        renderSend()

        composeRule.onNodeWithText("Subscription").assertExists()
        composeRule.onNodeWithText("Swipe To Pay").assertExists()
    }

    @Test
    fun `a drag begun on one send is not released on the next`() {
        renderSend()
        dragPastThreshold()

        composeRule.runOnUiThread { shown = opened }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("GRAB").performTouchInput { up() }
        composeRule.waitForIdle()

        assertEquals(emptyList(), released)
    }

    @Test
    fun `a swipe under way as the fee is estimated again counts only at the fee it began on`() {
        shown = reviewed.copy(onchainFeeUi = OnchainFeeUi(sats = 250L))
        renderSend()
        for (feeSats in listOf(300L, 250L)) {
            composeRule.runOnUiThread { shown = shown.copy(onchainFeeUi = OnchainFeeUi(sats = 250L)) }
            composeRule.waitForIdle()
            dragPastThreshold()

            composeRule.runOnUiThread { shown = shown.copy(onchainFeeUi = shown.onchainFeeUi.copy(isLoading = true)) }
            composeRule.waitForIdle()
            composeRule.runOnUiThread { shown = shown.copy(onchainFeeUi = OnchainFeeUi(sats = feeSats)) }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("GRAB").performTouchInput { up() }
            composeRule.waitForIdle()

            assertEquals(if (feeSats == 250L) listOf(shown) else emptyList(), released)
        }
    }

    @Test
    fun `a swipe under way does not count once the comment or a tag is another one`() {
        val tagged = reviewed.copy(selectedTags = persistentListOf("Lunch"), comment = "Thanks")
        shown = tagged
        renderSend()
        for (changed in listOf(tagged.copy(comment = "Thank you"), tagged.copy(selectedTags = persistentListOf()))) {
            dragPastThreshold()

            composeRule.runOnUiThread { shown = changed }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("GRAB").performTouchInput { up() }
            composeRule.waitForIdle()
            assertEquals(emptyList(), released)

            composeRule.runOnUiThread { shown = tagged }
            composeRule.waitForIdle()
        }
    }

    @Test
    fun `a Lightning fee estimated during a swipe leaves it alone`() {
        shown = reviewed.copy(payMethod = SendMethod.LIGHTNING)
        renderSend()
        dragPastThreshold()

        composeRule.runOnUiThread { shown = shown.copy(lightningFeeSats = 3L) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("GRAB").performTouchInput { up() }
        composeRule.waitForIdle()

        assertEquals(listOf(shown), released)
    }

    @Test
    fun `a send opened during a released swipe is not approved by it`() {
        releaseSwipe()

        composeRule.runOnUiThread { shown = opened }
        composeRule.mainClock.autoAdvance = true
        composeRule.mainClock.advanceTimeBy(1_000L)
        composeRule.waitForIdle()

        assertEquals(false, approvals.last())
        assertEquals(emptyList(), events)
    }

    @Test
    fun `a swipe pays the send it was made on when another opens right after it`() {
        val loadingShown = mutableListOf<Boolean>()
        onEvent = { loadingShown += isLocked }
        releaseSwipe()
        composeRule.mainClock.advanceTimeUntil { isLocked }

        composeRule.runOnUiThread { shown = opened }
        composeRule.mainClock.autoAdvance = true
        composeRule.mainClock.advanceTimeBy(1_000L)
        composeRule.waitForIdle()

        assertEquals(listOf<SendEvent>(SendEvent.SwipeToPay(reviewed.session)), events)
        assertEquals(listOf(true), loadingShown)
    }

    @Test
    fun `a send opened over the biometrics of another is not covered by them`() {
        val biometrics = requireNotNull(composeRule.activity.getSystemService(BiometricManager::class.java))
        Shadow.extract<ShadowBiometricManager>(biometrics).run {
            setCanAuthenticate(true)
            setAuthenticatorType(BiometricManager.Authenticators.BIOMETRIC_STRONG)
        }
        shown = reviewed.copy(shouldConfirmPay = true)
        renderSend(asksForBiometrics = true)
        composeRule.onNodeWithTag("Biometrics").assertExists()
        assertEquals(true, approvals.last())

        composeRule.runOnUiThread { shown = opened }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("Biometrics").assertDoesNotExist()
        assertEquals(false, approvals.last())
    }

    @Test
    fun `a send opened over a running payment does not show its loading`() {
        releaseSwipe()
        composeRule.mainClock.autoAdvance = true
        composeRule.waitUntil { events.isNotEmpty() }

        composeRule.runOnUiThread { shown = opened }
        composeRule.waitForIdle()
        dragPastThreshold()
        composeRule.onNodeWithTag("GRAB").performTouchInput { up() }
        composeRule.waitForIdle()

        assertEquals(listOf(reviewed, opened), released)
    }

    @Test
    fun `the late opening of a send leaves the loading of its swipe on`() {
        val handle = SavedStateHandle()
        renderSend(handle = handle)
        swipeToTheEnd()

        composeRule.runOnUiThread { handle.resetSendConfirm(isOpening = true) }
        composeRule.waitForIdle()

        assertEquals(true, isLocked)
    }

    @Test
    fun `a swipe is handled as soon as its loading is on screen`() {
        val loadingShown = mutableListOf<Boolean>()
        onEvent = { loadingShown += isLocked }
        releaseSwipe()
        composeRule.mainClock.advanceTimeUntil { isLocked }

        repeat(2) { composeRule.mainClock.advanceTimeByFrame() }

        assertEquals(listOf<SendEvent>(SendEvent.SwipeToPay(reviewed.session)), events)
        assertEquals(listOf(true), loadingShown)
    }

    @Test
    fun `a swipe refused as soon as it is handled goes back and takes another one`() {
        val handle = SavedStateHandle()
        onEvent = { handle.resetSendConfirm() }
        renderSend(handle = handle)
        val start = composeRule.onNodeWithTag("GRAB").getBoundsInRoot().left
        dragPastThreshold()
        composeRule.onNodeWithTag("GRAB").performTouchInput { up() }
        composeRule.waitUntil { events.isNotEmpty() }
        composeRule.waitForIdle()

        assertEquals(false, isLocked)
        assertEquals(start, composeRule.onNodeWithTag("GRAB").getBoundsInRoot().left)

        dragPastThreshold()
        composeRule.onNodeWithTag("GRAB").performTouchInput { up() }
        composeRule.waitUntil { events.size == 2 }
        assertEquals(listOf(reviewed, reviewed), released)
    }

    @Test
    fun `a circle caught as it goes back for a prepared fee does not approve that fee`() {
        renderSend()
        val start = composeRule.onNodeWithTag("GRAB").getBoundsInRoot().left
        swipeToTheEnd()
        composeRule.waitForIdle()
        val end = composeRule.onNodeWithTag("GRAB").getBoundsInRoot().left
        composeRule.mainClock.autoAdvance = false

        composeRule.runOnUiThread {
            shown = reviewed.copy(onchainFeeUi = OnchainFeeUi(sats = 500L), isPreparedFeeReview = true)
        }
        composeRule.mainClock.advanceTimeUntil { composeRule.onNodeWithTag("GRAB").getBoundsInRoot().left < end }
        composeRule.onNodeWithTag("GRAB").performTouchInput {
            down(center)
            moveBy(Offset(x = viewConfiguration.touchSlop + 1f, y = 0f))
            // To the end, though from where it was caught
            repeat(5) { moveBy(Offset(x = (end - start).toPx() * 0.12f, y = 0f)) }
            up()
        }
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()

        assertEquals(listOf(reviewed), released)
        assertEquals(start, composeRule.onNodeWithTag("GRAB").getBoundsInRoot().left)
    }

    @Test
    fun `a swipe that failed or left for another screen takes another one`() {
        val handle = SavedStateHandle()
        renderSend(handle = handle)
        swipeToTheEnd()

        composeRule.runOnUiThread { handle.resetSendConfirm() }
        composeRule.waitForIdle()

        assertEquals(false, isLocked)
    }

    @Test
    fun `a swipe on one send does not stop the first payment of the next from going out by itself`() {
        releaseSwipe()
        composeRule.mainClock.autoAdvance = true
        composeRule.waitUntil { events.isNotEmpty() }
        composeRule.onNodeWithTag("AutoPay").assertDoesNotExist()

        composeRule.runOnUiThread {
            shown = opened.copy(isInitialSubscriptionPayment = true, initialSubscriptionPaymentAutoStartPending = true)
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("AutoPay").assertExists()
    }

    private fun swipeToTheEnd() {
        dragPastThreshold()
        composeRule.onNodeWithTag("GRAB").performTouchInput { up() }
        composeRule.waitUntil { events.isNotEmpty() }
        assertEquals(true, isLocked)
    }

    private fun click(tag: String) {
        // Past the click debounce, which reads the system clock
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        composeRule.onNodeWithTag(tag).performClick()
    }

    private fun releaseSwipe() {
        renderSend()
        releaseSwipeOnScreen()
    }

    private fun releaseSwipeOnScreen() {
        composeRule.mainClock.autoAdvance = false
        dragPastThreshold()
        composeRule.onNodeWithTag("GRAB").performTouchInput { up() }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(listOf(reviewed), released)
        assertEquals(true, approvals.last())
    }

    private fun dragPastThreshold() {
        composeRule.onNodeWithTag("GRAB").performTouchInput {
            down(center)
            // Past the threshold but short of the end, so the rest is animated
            repeat(10) { moveBy(Offset(x = width * 0.27f, y = 0f)) }
        }
    }

    private fun renderSend(asksForBiometrics: Boolean = false, handle: SavedStateHandle = SavedStateHandle()) {
        val settings = mock<SettingsViewModel> {
            on { isPinEnabled } doReturn MutableStateFlow(asksForBiometrics)
            on { isPinForPaymentsEnabled } doReturn MutableStateFlow(asksForBiometrics)
            on { isBiometricEnabled } doReturn MutableStateFlow(asksForBiometrics)
        }
        val app = mock<AppViewModel> {
            on { canUseBiometrics } doReturn MutableStateFlow(asksForBiometrics)
        }
        composeRule.setContent {
            CompositionLocalProvider(
                LocalInspectionMode provides true,
                LocalSettingsViewModel provides settings,
                LocalAppViewModel provides app,
            ) {
                AppThemeSurface {
                    SendConfirmScreen(
                        savedStateHandle = handle,
                        uiState = shown,
                        isNodeRunning = isNodeRunning,
                        canAutoStart = false,
                        canGoBack = true,
                        onBack = {},
                        onEvent = {
                            events += it
                            onEvent()
                        },
                        onClickAddTag = { addTagClicks++ },
                        onClickTag = {},
                        onNavigateToPin = {},
                        onLockChange = { isLocked = it },
                        onApprovalChange = { approvals += it },
                        onSwipeRelease = { released.add(it) },
                        autoPayContent = { Box(Modifier.testTag("AutoPay")) },
                    )
                }
            }
        }
        composeRule.waitForIdle()
    }
}
