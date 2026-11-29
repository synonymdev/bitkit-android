package to.bitkit.wear.ui.screens.receive

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.wear.ui.components.NfcHintState
import to.bitkit.wear.ui.components.RecordingHapticFeedback
import to.bitkit.wear.ui.components.WearPreview
import to.bitkit.wear.ui.screens.home.DisplayAmount
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/** What the receive QR screen shows once paid, in ambient mode and while it rests. */
@Config(sdk = [34], qualifiers = "w227dp-h227dp-round")
@RunWith(RobolectricTestRunner::class)
class ReceiveQrContentTest {
    private companion object {
        /** A few frames, enough for a change of state to show, well within the confetti's 2 s. */
        const val FRAMES_MS = 100L
    }

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private fun advanceFrames() {
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeBy(FRAMES_MS)
    }

    private val paid = ReceiveUiState(paidId = "payment-0", paidAmount = DisplayAmount(symbol = "₿", text = "50 000"))
    private val shown = ReceiveUiState(qrContent = "LNBCRT1TEST")
    private var shows = 0
    private var refreshes = 0
    private var nfcSettingsOpens = 0

    @Test
    fun `a paid invoice shows the check with its amount`() {
        setContent(paid, isAmbient = false)

        composeRule.onNodeWithTag("WatchReceivePaid").assertExists()
        composeRule.onNodeWithContentDescription("Paid").assertExists()
        composeRule.onNodeWithTag("WatchReceivePaidAmount", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithText("50 000", useUnmergedTree = true).assertExists()
    }

    @Test
    fun `the paid check is no button, and the button below it makes a new invoice`() {
        setContent(paid, isAmbient = false)

        composeRule.onNodeWithTag("WatchReceivePaid").assertHasNoClickAction()
        composeRule.onNodeWithText("New invoice", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag("WatchReceiveNew").performClick()
        composeRule.waitForIdle()

        assertEquals(1, refreshes)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w192dp-h192dp-round")
    fun `the new invoice button stays clear of the paid amount on the smallest round screen`() {
        setContent(paid, isAmbient = false)

        val paidBounds = composeRule.onNodeWithTag("WatchReceivePaid").fetchSemanticsNode().boundsInRoot
        val button = composeRule.onNodeWithTag("WatchReceiveNew").fetchSemanticsNode().boundsInRoot
        assertTrue(paidBounds.bottom <= button.top, "$paidBounds overlaps $button")
    }

    @Test
    fun `a paid invoice in ambient mode shows the check without its amount`() {
        setContent(paid, isAmbient = true)

        composeRule.onNodeWithTag("WatchReceiveNew").assertDoesNotExist()

        composeRule.onNodeWithTag("WatchReceivePaid").assertExists()
        composeRule.onNodeWithContentDescription("Paid").assertExists()
        composeRule.onNodeWithTag("WatchReceivePaidAmount", useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithText("50 000", useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithText("₿", useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithTag("WatchReceiveHidden").assertDoesNotExist()
    }

    @Test
    fun `a paid invoice celebrates once, and waking from ambient mode does not play it again`() {
        composeRule.mainClock.autoAdvance = false
        var isAmbient by mutableStateOf(false)
        setContent(paid, isAmbient = { isAmbient })
        advanceFrames()
        composeRule.onNodeWithTag("WatchConfetti").assertExists()

        isAmbient = true
        advanceFrames()
        composeRule.onNodeWithTag("WatchConfetti").assertDoesNotExist()

        isAmbient = false
        advanceFrames()
        composeRule.onNodeWithTag("WatchConfetti").assertDoesNotExist()
        composeRule.onNodeWithTag("WatchReceivePaidAmount", useUnmergedTree = true).assertExists()
    }

    @Test
    fun `an invoice paid in ambient mode has no confetti, then or on waking`() {
        composeRule.mainClock.autoAdvance = false
        var isAmbient by mutableStateOf(true)
        setContent(paid, isAmbient = { isAmbient })
        advanceFrames()
        composeRule.onNodeWithTag("WatchConfetti").assertDoesNotExist()

        isAmbient = false
        advanceFrames()
        composeRule.onNodeWithTag("WatchConfetti").assertDoesNotExist()
        composeRule.onNodeWithTag("WatchReceivePaid").assertExists()
    }

    @Test
    fun `the next paid invoice is celebrated too`() {
        composeRule.mainClock.autoAdvance = false
        var uiState by mutableStateOf(paid)
        composeRule.setContent {
            WearPreview { ReceiveQrContent(uiState = uiState, isAmbient = false, onRefreshClick = {}) }
        }
        composeRule.mainClock.advanceTimeBy(2_100)
        composeRule.onNodeWithTag("WatchConfetti").assertDoesNotExist()

        uiState = shown
        advanceFrames()
        uiState = paid.copy(paidId = "payment-1")
        advanceFrames()

        composeRule.onNodeWithTag("WatchConfetti").assertExists()
    }

    @Test
    fun `a paid invoice plays its haptic once, and not again when the screen is made again`() {
        val haptic = RecordingHapticFeedback()
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent {
            WearPreview {
                CompositionLocalProvider(LocalHapticFeedback provides haptic) {
                    ReceiveQrContent(uiState = paid, isAmbient = false, onRefreshClick = {})
                }
            }
        }
        composeRule.waitForIdle()
        assertEquals(listOf(HapticFeedbackType.LongPress), haptic.played)

        restoration.emulateSavedInstanceStateRestore()
        composeRule.waitForIdle()

        assertEquals(listOf(HapticFeedbackType.LongPress), haptic.played)
        composeRule.onNodeWithTag("WatchConfetti").assertDoesNotExist()
    }

    @Test
    fun `an invoice paid in ambient mode plays its haptic, and waking does not play it again`() {
        val haptic = RecordingHapticFeedback()
        var isAmbient by mutableStateOf(true)
        composeRule.setContent {
            WearPreview {
                CompositionLocalProvider(LocalHapticFeedback provides haptic) {
                    ReceiveQrContent(uiState = paid, isAmbient = isAmbient, onRefreshClick = {})
                }
            }
        }
        composeRule.waitForIdle()
        isAmbient = false
        composeRule.waitForIdle()

        assertEquals(listOf(HapticFeedbackType.LongPress), haptic.played)
    }

    @Test
    fun `a tap anywhere on the resting screen shows the qr again`() {
        setContent(shown, isAmbient = false, isResting = true)
        val hidden = composeRule.onNodeWithTag("WatchReceiveHidden")

        hidden.assertContentDescriptionEquals("QR hidden")
        assertEquals(composeRule.onRoot().fetchSemanticsNode().size, hidden.fetchSemanticsNode().size)
        // The click debounce counts from the uptime, which starts at zero here.
        ShadowSystemClock.advanceBy(2.seconds.toJavaDuration())
        hidden.performTouchInput { click(percentOffset(0.5f, 0.1f)) }
        composeRule.waitForIdle()

        assertEquals(1, shows)
    }

    @Test
    fun `the qr hidden by ambient mode takes no tap`() {
        setContent(shown, isAmbient = true)

        composeRule.onNodeWithTag("WatchReceiveHidden").assertHasNoClickAction()
        composeRule.onNodeWithTag("WatchReceiveQr").assertDoesNotExist()
    }

    @Test
    fun `the nfc hint shows below the qr, clear of its square`() = assertHintPlaced()

    @Test
    @Config(sdk = [34], qualifiers = "w192dp-h192dp-round")
    fun `the nfc hint shows below the qr, clear of its square, on the smallest round screen`() = assertHintPlaced()

    @Test
    fun `the nfc hint with nfc off sits in the same place and opens the nfc settings`() = assertDisabledHint()

    @Test
    @Config(sdk = [34], qualifiers = "w192dp-h192dp-round")
    fun `the nfc hint with nfc off stays on the smallest round screen and opens the nfc settings`() =
        assertDisabledHint()

    private fun assertHintPlaced() {
        setContent(shown, isAmbient = false, nfcHint = NfcHintState.Active)

        val hint = composeRule.onNodeWithTag("WatchReceiveNfc")
        hint.assertContentDescriptionEquals("Tap to receive")
        val qr = composeRule.onNodeWithTag("WatchReceiveQr").fetchSemanticsNode().boundsInRoot
        val bounds = hint.fetchSemanticsNode().boundsInRoot
        val screen = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue(bounds.top >= qr.bottom, "$bounds overlaps $qr")
        assertTrue(bounds.bottom <= screen.bottom, "$bounds leaves $screen")
        assertEquals(screen.center.x, bounds.center.x, 1f)
        // Its corners stay inside the round screen.
        val radius = screen.width / 2
        val corner = bounds.bottomRight - screen.center
        assertTrue(corner.getDistance() <= radius, "$bounds leaves the round screen")
    }

    /** The disabled hint's bounds are its touch area: on screen, around the place of the active hint's icon. */
    private fun assertDisabledHint() {
        setContent(shown, isAmbient = false, nfcHint = NfcHintState.Disabled)

        val hint = composeRule.onNodeWithTag("WatchReceiveNfcOff")
        hint.assertContentDescriptionEquals("NFC off")
        hint.assert(
            SemanticsMatcher("click label is 'Open NFC settings'") {
                it.config.getOrNull(SemanticsActions.OnClick)?.label == "Open NFC settings"
            }
        )
        composeRule.onNodeWithTag("WatchReceiveNfc").assertDoesNotExist()
        val bounds = hint.fetchSemanticsNode().boundsInRoot
        val screen = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
        val qr = composeRule.onNodeWithTag("WatchReceiveQr").fetchSemanticsNode().boundsInRoot
        assertTrue(bounds.bottom <= screen.bottom + 0.5f, "$bounds leaves $screen")
        assertTrue(bounds.top >= screen.top && bounds.left >= screen.left && bounds.right <= screen.right)
        assertEquals(screen.center.x, bounds.center.x, 1f)
        // The icon keeps the active hint's place: centred in the strip below the QR's square.
        val density = composeRule.density.density
        val iconCenterY = bounds.top + 14 * density + 10 * density
        assertEquals((qr.bottom + screen.bottom) / 2, iconCenterY, 1.5f)
        ShadowSystemClock.advanceBy(2.seconds.toJavaDuration())
        hint.performTouchInput { click() }
        composeRule.waitForIdle()

        assertEquals(1, nfcSettingsOpens)
    }

    @Test
    fun `no nfc hint shows in ambient mode`() {
        setContent(shown, isAmbient = true, nfcHint = NfcHintState.Active)
        composeRule.onNodeWithTag("WatchReceiveNfc").assertDoesNotExist()
    }

    @Test
    fun `no nfc hint shows while the qr rests`() {
        setContent(shown, isAmbient = false, isResting = true, nfcHint = NfcHintState.Active)
        composeRule.onNodeWithTag("WatchReceiveNfc").assertDoesNotExist()
    }

    @Test
    fun `no nfc hint shows once paid`() {
        setContent(paid, isAmbient = false, nfcHint = NfcHintState.Active)
        composeRule.onNodeWithTag("WatchReceiveNfc").assertDoesNotExist()
    }

    @Test
    fun `the qr shows without a hint when there is none`() {
        setContent(shown, isAmbient = false)

        composeRule.onNodeWithTag("WatchReceiveQr").assertExists()
        composeRule.onNodeWithTag("WatchReceiveNfc").assertDoesNotExist()
        composeRule.onNodeWithTag("WatchReceiveNfcOff").assertDoesNotExist()
    }

    private fun setContent(
        uiState: ReceiveUiState,
        isAmbient: Boolean,
        isResting: Boolean = false,
        nfcHint: NfcHintState = NfcHintState.Hidden,
    ) = setContent(uiState, isAmbient = { isAmbient }, isResting = isResting, nfcHint = nfcHint)

    private fun setContent(
        uiState: ReceiveUiState,
        isAmbient: () -> Boolean,
        isResting: Boolean = false,
        nfcHint: NfcHintState = NfcHintState.Hidden,
    ) {
        composeRule.setContent {
            WearPreview {
                ReceiveQrContent(
                    uiState = uiState,
                    isAmbient = isAmbient(),
                    onRefreshClick = { refreshes++ },
                    isResting = isResting,
                    nfcHint = nfcHint,
                    onShowClick = { shows++ },
                    onNfcSettingsClick = { nfcSettingsOpens++ },
                )
            }
        }
    }
}
