package to.bitkit.ui.screens.wallets.send

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.synonym.bitkitcore.LightningInvoice
import com.synonym.bitkitcore.LnurlPayData
import com.synonym.bitkitcore.NetworkType
import kotlinx.collections.immutable.persistentListOf
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.LnurlParams
import to.bitkit.viewmodels.SanityWarning
import to.bitkit.viewmodels.SendEvent
import to.bitkit.viewmodels.SendMethod
import to.bitkit.viewmodels.SendUiState
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@RunWith(RobolectricTestRunner::class)
class SendConfirmLockTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Config(sdk = [34])
    @Test
    fun `the amount warning frees the confirm while the user answers it`() {
        var isLocked = true
        composeRule.setContent {
            isLocked = rememberConfirmLock(
                isLoading = true,
                isSwipeRunning = true,
                uiState = SendUiState(showSanityWarningDialog = SanityWarning.OVER_HALF_BALANCE),
            )
        }
        advanceBy(SWIPE_IDLE_RELEASE / 4)

        assertFalse(isLocked)
    }

    @Config(sdk = [34])
    @Test
    fun `a swipe accepting a prepared fee locks the confirm`() {
        var isLoading by mutableStateOf(false)
        var isLocked = true
        composeRule.setContent {
            isLocked = rememberConfirmLock(
                isLoading = isLoading,
                isSwipeRunning = true,
                uiState = SendUiState(isPreparedFeeReview = true),
            )
        }
        advanceBy(SWIPE_IDLE_RELEASE / 4)
        assertFalse(isLocked)

        composeRule.runOnUiThread { isLoading = true }
        advanceBy(SWIPE_IDLE_RELEASE / 4)

        assertTrue(isLocked)
    }

    @Config(sdk = [34])
    @Test
    fun `a closed biometrics prompt locks again from its first composition`() {
        var showBiometrics by mutableStateOf(true)
        val composed = mutableListOf<Boolean>()
        composeRule.setContent {
            composed += rememberConfirmLock(
                isLoading = true,
                isSwipeRunning = false,
                uiState = SendUiState(),
                showBiometrics = showBiometrics,
            )
        }
        advanceBy(SWIPE_IDLE_RELEASE * 2)
        assertFalse(composed.last())
        val prompted = composed.size

        composeRule.runOnUiThread { showBiometrics = false }
        advanceBy(SWIPE_IDLE_RELEASE / 4)

        val afterClose = composed.drop(prompted)
        assertTrue(afterClose.isNotEmpty())
        assertTrue(afterClose.all { it }, "compositions after close: $afterClose")
    }

    @Config(sdk = [34], qualifiers = "w411dp-h891dp")
    @Test
    fun `the lock hides back and blocks edits on its own`() {
        val (backs, addTags) = renderConfirm(isLocked = true)

        composeRule.onNodeWithTag("NavigationBack").assertDoesNotExist()
        composeRule.onNodeWithTag("TagsAddSend").performScrollTo().performClick()

        assertEquals(0, addTags.size)
        assertEquals(0, backs.size)
    }

    @Config(sdk = [34], qualifiers = "w411dp-h891dp")
    @Test
    fun `an unlocked confirm takes edits`() {
        val (_, addTags) = renderConfirm(isLocked = false)

        composeRule.onNodeWithTag("TagsAddSend").performScrollTo().performClick()

        assertEquals(1, addTags.size)
    }

    @Config(sdk = [34], qualifiers = "w411dp-h891dp")
    @Test
    fun `a payment that loads takes no tags, from Spending or Savings`() {
        var state by mutableStateOf(review(0L, 50_000u).copy(selectedTags = persistentListOf("Lunch")))
        renderConfirm(isLocked = false, isLoading = { true }) { state }

        for (method in SendMethod.entries) {
            composeRule.runOnIdle { state = state.copy(payMethod = method) }

            composeRule.onNodeWithTag("TagsAddSend").assertHasNoClickAction()
            composeRule.onNodeWithTag("Tag-Lunch").assertHasNoClickAction()
        }
    }

    @Config(sdk = [34], qualifiers = "w411dp-h891dp")
    @Test
    fun `the comment field shows the comment that is sent`() {
        val lnurl = LnurlPayData("lnurl", "https://example.com", 1_000u, 100_000_000u, "[]", 5u, false, null)
        var state by mutableStateOf(review(1L, 1_000u).copy(lnurl = LnurlParams.LnurlPay(lnurl), comment = "Thank"))
        var isLoading by mutableStateOf(false)
        val typed = mutableListOf<SendEvent>()
        renderConfirm(isLocked = false, isLoading = { isLoading }, onEvent = { typed += it }) { state }
        val field = composeRule.onNodeWithTag("CommentInput")

        // More than the LNURL takes
        field.performTextInput("s")
        field.assertTextEquals("Thank")
        assertEquals<List<SendEvent>>(listOf(SendEvent.CommentChange("Thank", session = 1L)), typed)

        // An emoji that doesn't fit whole
        field.performTextReplacement("abcd😀")
        field.assertTextEquals("abcd")
        assertEquals<SendEvent>(SendEvent.CommentChange("abcd", session = 1L), typed.last())

        // Typed once the swipe was released
        field.performTextReplacement("Hi")
        field.assertTextEquals("Hi")
        composeRule.runOnIdle { isLoading = true }
        field.assertTextEquals("Thank")

        // Typed as another send with the same comment opened
        composeRule.runOnIdle { isLoading = false }
        field.performTextReplacement("Hi")
        composeRule.runOnIdle { state = state.copy(session = 2L) }
        field.assertTextEquals("Thank")
    }

    @Config(sdk = [34], qualifiers = "w411dp-h891dp")
    @Test
    fun `a replacing link waits for its own amount before showing the review`() {
        var state by mutableStateOf(review(1L, 1_000u))
        renderConfirm(isLocked = false) { state }
        composeRule.onNodeWithTag("ReviewAmount").assertExists()

        composeRule.runOnIdle { state = SendUiState(session = 2L) }
        composeRule.onNodeWithTag("ReviewAmount").assertDoesNotExist()
        composeRule.onNodeWithTag("SendConfirmContent").assertDoesNotExist()

        composeRule.runOnIdle { state = review(2L, 1_500u) }
        composeRule.onNodeWithTag("ReviewAmount").assertExists()
        composeRule.onNodeWithTag("SendConfirmContent").assertExists()
    }

    private fun review(session: Long, amount: ULong) = SendUiState(
        session = session,
        amount = amount,
        isAmountInputValid = true,
        payMethod = SendMethod.LIGHTNING,
        decodedInvoice = INVOICE.copy(amountSatoshis = 0u),
    )

    private fun renderConfirm(
        isLocked: Boolean,
        // Off, so only the lock gates the rows that loading also disables
        isLoading: () -> Boolean = { false },
        onEvent: (SendEvent) -> Unit = {},
        state: () -> SendUiState = { review(0L, 50_000u) },
    ): Pair<List<Unit>, List<Unit>> {
        val backs = mutableListOf<Unit>()
        val addTags = mutableListOf<Unit>()
        composeRule.setContent {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                AppThemeSurface {
                    SendConfirmContent(
                        uiState = state(),
                        isNodeRunning = true,
                        isLoading = isLoading(),
                        showBiometrics = false,
                        isLocked = isLocked,
                        onEvent = onEvent,
                        onBack = { backs += Unit },
                        onClickAddTag = { addTags += Unit },
                        initialShowDetails = true,
                        modifier = Modifier.sheetHeight()
                    )
                }
            }
        }
        // Past the click debounce, which reads the system clock
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        return backs to addTags
    }

    @Config(sdk = [34])
    @Test
    fun `a swipe with nothing running for it frees the confirm after a second`() {
        var isSwipeRunning by mutableStateOf(true)
        var isLocked = false
        composeRule.setContent {
            isLocked = rememberConfirmLock(isLoading = true, isSwipeRunning = isSwipeRunning, uiState = SendUiState())
        }
        advanceBy(SWIPE_IDLE_RELEASE * 2)
        assertTrue(isLocked)

        composeRule.runOnUiThread { isSwipeRunning = false }
        advanceBy(SWIPE_IDLE_RELEASE / 2)
        assertTrue(isLocked)
        advanceBy(SWIPE_IDLE_RELEASE)

        assertFalse(isLocked)
    }

    @Config(sdk = [34])
    @Test
    fun `a pending pay confirmation with nothing running stays locked`() {
        var isLocked = false
        composeRule.setContent {
            isLocked = rememberConfirmLock(
                isLoading = true,
                isSwipeRunning = false,
                uiState = SendUiState(shouldConfirmPay = true),
            )
        }
        advanceBy(5.seconds)

        assertTrue(isLocked)
    }

    @Config(sdk = [34])
    @Test
    fun `a new run after the idle release locks from its first composition`() {
        var isSwipeRunning by mutableStateOf(false)
        val composed = mutableListOf<Pair<Boolean, Boolean>>()
        composeRule.setContent {
            val locked = rememberConfirmLock(isLoading = true, isSwipeRunning = isSwipeRunning, uiState = SendUiState())
            composed += isSwipeRunning to locked
        }
        advanceBy(SWIPE_IDLE_RELEASE * 2)
        assertEquals(false to false, composed.last())
        val released = composed.size

        composeRule.runOnUiThread { isSwipeRunning = true }
        advanceBy(SWIPE_IDLE_RELEASE / 4)

        val afterFlip = composed.drop(released)
        assertTrue(afterFlip.isNotEmpty())
        assertTrue(afterFlip.all { (running, locked) -> !running || locked }, "compositions after flip: $afterFlip")
    }

    private fun advanceBy(duration: Duration) {
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(duration.inWholeMilliseconds)
        composeRule.waitForIdle()
    }

    private companion object {
        val INVOICE = LightningInvoice(
            bolt11 = "lnbcrt1p5frwyedq2gf5hg6mfwsnp4qdkkcte90vc7c5z6z72uu5p2schwkmlx9j704tuwm2z59wfgku46xpp56yfmwmfxtl",
            paymentHash = ByteArray(0),
            amountSatoshis = 50_000u,
            timestampSeconds = 0u,
            expirySeconds = 3600u,
            isExpired = false,
            networkType = NetworkType.REGTEST,
            payeeNodeId = null,
            description = "Coffee",
        )
    }
}
