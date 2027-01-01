package to.bitkit.ui.screens.wallets.send

import android.hardware.biometrics.BiometricManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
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
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import to.bitkit.ui.LocalAppViewModel
import to.bitkit.ui.LocalSettingsViewModel
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.AppViewModel
import to.bitkit.viewmodels.SendEvent
import to.bitkit.viewmodels.SendMethod
import to.bitkit.viewmodels.SendUiState
import to.bitkit.viewmodels.SettingsViewModel
import kotlin.test.assertEquals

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
    private var isSavingsScanOwed by mutableStateOf(false)
    private var isNodeRunning by mutableStateOf(true)
    private val released = mutableListOf<SendUiState>()
    private val approvals = mutableListOf<Boolean>()
    private val events = mutableListOf<SendEvent>()
    private var isLocked = false
    private var isSwipeRunning by mutableStateOf(false)

    @Test
    fun `a node stop during a released swipe ends its approval`() {
        releaseSwipe()

        composeRule.runOnUiThread { isNodeRunning = false }
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()

        assertEquals(false, approvals.last())
    }

    @Test
    fun `only a send of all savings says that a scan can still find more`() {
        val max = reviewed.copy(payMethod = SendMethod.ONCHAIN, isMaxAmount = true)
        shown = max
        renderSend()
        composeRule.onNodeWithTag("SendMaxStillScanning").assertDoesNotExist()

        composeRule.runOnUiThread { isSavingsScanOwed = true }
        composeRule.onNodeWithTag("SendMaxStillScanning").assertExists()

        listOf(
            max.copy(isMaxAmount = false),
            max.copy(hardwareWalletId = "trezor"),
            max.copy(payMethod = SendMethod.LIGHTNING),
        ).forEach {
            composeRule.runOnUiThread { shown = it }
            composeRule.onNodeWithTag("SendMaxStillScanning").assertDoesNotExist()
        }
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
    fun `a review opened again takes no swipe while the one before it runs`() {
        isSwipeRunning = true
        renderSend()
        assertEquals(true, isLocked)
        swipe()
        assertEquals(emptyList(), released)

        composeRule.runOnUiThread { isSwipeRunning = false }
        composeRule.waitForIdle()
        assertEquals(false, isLocked)
        swipe()
        assertEquals(listOf(reviewed), released)
        assertEquals(listOf<SendEvent>(SendEvent.SwipeToPay(reviewed.session)), events)
    }

    @Test
    fun `a higher prepared fee takes a swipe while its payment waits`() {
        isSwipeRunning = true
        shown = reviewed.copy(isPreparedFeeReview = true)
        renderSend()
        swipe()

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
        releaseSwipe()
        composeRule.mainClock.advanceTimeUntil { isLocked }
        assertEquals(emptyList(), events)

        composeRule.runOnUiThread { shown = opened }
        composeRule.mainClock.autoAdvance = true
        composeRule.mainClock.advanceTimeBy(1_000L)
        composeRule.waitForIdle()

        assertEquals(listOf<SendEvent>(SendEvent.SwipeToPay(reviewed.session)), events)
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

    private fun releaseSwipe() {
        renderSend()
        composeRule.mainClock.autoAdvance = false
        dragPastThreshold()
        composeRule.onNodeWithTag("GRAB").performTouchInput { up() }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(listOf(reviewed), released)
        assertEquals(true, approvals.last())
    }

    private fun swipe() {
        dragPastThreshold()
        composeRule.onNodeWithTag("GRAB").performTouchInput { up() }
        composeRule.waitForIdle()
    }

    private fun dragPastThreshold() {
        composeRule.onNodeWithTag("GRAB").performTouchInput {
            down(center)
            // Past the threshold but short of the end, so the rest is animated
            repeat(10) { moveBy(Offset(x = width * 0.27f, y = 0f)) }
        }
    }

    private fun renderSend(asksForBiometrics: Boolean = false) {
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
                        savedStateHandle = SavedStateHandle(),
                        uiState = shown,
                        isNodeRunning = isNodeRunning,
                        isSavingsScanOwed = isSavingsScanOwed,
                        canAutoStart = false,
                        canGoBack = true,
                        onBack = {},
                        onEvent = { events += it },
                        onClickAddTag = {},
                        onClickTag = {},
                        onNavigateToPin = {},
                        isSwipeRunning = isSwipeRunning,
                        onLockChange = { isLocked = it },
                        onApprovalChange = { approvals += it },
                        onSwipeRelease = { released.add(it) },
                    )
                }
            }
        }
        composeRule.waitForIdle()
    }
}
